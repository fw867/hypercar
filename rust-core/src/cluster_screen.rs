//! Receiver-requested instrument map. The source, socket, cipher and cancellation belong to type 111.
use crate::{
    airplay::{self, display_kind, display_uuid, uuid_text},
    bplist::{self, Value},
    screen::{InstrumentFirstWriteTimeout, ScreenCipher, ScreenSender},
    screen_session::{setup_stream, ScreenSession},
};
use jni::objects::{GlobalRef, JByteArray, JLongArray};
use std::io;
use std::{sync::{Arc, atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering}}, time::{Duration, Instant}};
use tokio::sync::watch;
use crate::receiver_ui::same_uuid;
use crate::video_feedback::InstrumentTarget;

pub(crate) const MAP_URL: &str = "maps:/car/instrumentcluster/map";
const INSTRUMENT_ROOT: &str = "maps:/car/instrumentcluster";

pub(crate) fn instrument_urls(root_first: bool) -> Value {
    // Keep the existing preferred URL first for both MGU and ordinary receivers.
    let urls = if root_first { [INSTRUMENT_ROOT, MAP_URL] } else { [MAP_URL, INSTRUMENT_ROOT] };
    Value::array(urls.into_iter().map(Value::str).collect())
}
const BMW_IC_UUID: &str = "dd44b566-fa53-4893-b573-b6344b262958";
const BMW_FIRST_IDR_WINDOW: Duration = Duration::from_secs(3);
const STOP_RECORD_DRAIN: Duration = Duration::from_millis(100);
const SHOW_UI_WAIT_AFTER_SETUP: Duration = Duration::from_millis(500);
const ID85_MAP_RETURN_DELAY: Duration = Duration::from_millis(500);
const ID85_RETURN_CAPTURE_LEAD: Duration = Duration::from_millis(250);
const ID85_RETURN_REPLAY_DELAY: Duration = Duration::from_secs(1);
// JNI-only flag for ClusterMapEncoder.nextSample. Never part of the receiver's map options.
const CHECK_ENCODED_IDR: u8 = 0x80;
const PROBE_IDLE_AFTER: Duration = Duration::from_secs(2);
// Two 5 FPS frame intervals plus time to write the configuration and live IDR.
const ID85_LIVE_IDR_BUDGET: Duration = Duration::from_millis(500);
const PROBE_HANDOFF_GRACE: Duration = Duration::from_millis(50);
const BMW_FIRST_IDR_RECOVERY_WAIT: Duration = Duration::from_secs(15);
const GENERIC_FIRST_IDR_WINDOW: Duration = Duration::from_secs(3);
const GUIDANCE_POLL: Duration = Duration::from_millis(125);
const CARWITH_REBIND_WINDOW: Duration = Duration::from_secs(20);
const VERIFIER_POLL: Duration = Duration::from_millis(100);
const MAP_REBIND_WINDOW: Duration = Duration::from_secs(2);
// Existing allocations only: bounded permission retries, a 12s UserService bind
// and a fresh window observation. Ordinary display changes keep the short window.
const MAP_SERVICE_RECOVERY: Duration = Duration::from_secs(20);
const BMW_STAGE_UUID: &str = "513c7fee-d270-4ee2-8c85-514d425899e4";
// DiPlay's AirPlayInfoPlist declares these as a pair, even with an OEM model/name.
pub(crate) const DIPLAY_MAIN_UUID: &str = "b7e6c5a0-1111-4000-8000-000000000001";
const DIPLAY_ALT_UUID: &str = "b7e6c5a0-2222-4000-8000-000000000002";

fn map_url_options(url: &str) -> Option<u8> {
    parse_map_url(url, true)
}

// Routing tolerates receiver extensions. Diagnostics never echo their keys or values.
fn parse_map_url(url: &str, allow_extensions: bool) -> Option<u8> {
    let (path, query) = url.split_once('?').map_or((url, None), |(p, q)| (p, Some(q)));
    if !matches!(path, INSTRUMENT_ROOT | MAP_URL) { return None; }
    let Some(query) = query else { return Some(0); };
    if query.contains('#') || query.bytes().any(|b| b.is_ascii_control()) { return None; }
    let mut options = 0;
    let mut seen = 0;
    for option in query.split('&') {
        let (name, value) = option.split_once('=').unwrap_or((option, ""));
        // Encoded keys must not bypass duplicate or content-type checks.
        if name.is_empty() || name.contains('%') { return None; }
        let (mask, flag) = match name {
            "showCompass" | "showETA" | "showSpeedLimit" => {
                let enabled = match value {
                    "1" => true,
                    "0" => false,
                    v if v.eq_ignore_ascii_case("yes") || v.eq_ignore_ascii_case("user") => true,
                    v if v.eq_ignore_ascii_case("no") => false,
                    _ => return None,
                };
                match name {
                    "showCompass" => (0b0001, u8::from(enabled)),
                    "showETA" => (0b0110, if enabled { 0b0010 } else { 0b0100 }),
                    _ => (0b1000, if enabled { 0 } else { 0b1000 }),
                }
            }
            // This option selects content, not decoration. Never treat a card as a map.
            "mapsPresentation" => {
                if !value.eq_ignore_ascii_case("map") && !value.eq_ignore_ascii_case("anycontent") {
                    return None;
                }
                (0b10000, 0)
            }
            // Layout hints (e.g. maneuverLayout) cannot override the negotiated safe area.
            _ if allow_extensions => continue,
            _ => return None,
        };
        if seen & mask != 0 { return None; }
        seen |= mask;
        options |= flag;
    }
    Some(options)
}

fn diagnostic_map_url(url: &str) -> &str {
    if parse_map_url(url, false).is_some() { url } else { "<unknown_options>" }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct Display {
    uuid: String,
    width: i32,
    height: i32,
    safe: [i32; 4],
    background: [i32; 4],
    view_areas: Vec<Option<ViewSafeArea>>,
    initial_appearance: (Option<bool>, Option<bool>),
    encoder_fps: i32,
    declared_max_fps: Option<i32>,
    initial_map: Option<u8>,
    initial_other_content: bool,
    suggest_urls: Vec<String>,
    bmw_instrument: bool,
    id9_dual_panel: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct ViewSafeArea { safe: [i32; 4], background: [i32; 4] }

fn declares_display(info: &Value, stream_type: i64, id: &str) -> bool {
    info.get("displays").and_then(Value::as_array).is_some_and(|entries| entries.iter().any(|d|
        display_kind(d) == Some(stream_type) && display_uuid(d).is_some_and(|uuid| same_uuid(&uuid, id))))
}

fn mgu_auxiliary_uuid(uuid: &str) -> bool {
    same_uuid(uuid, BMW_IC_UUID) || same_uuid(uuid, BMW_STAGE_UUID)
}

// UUID echoes are optional. If present, all aliases (including duplicate
// keys) must name the same panel as the authenticated type 111 declaration.
pub(crate) fn panel_aliases_match(value: &Value, owner: &str) -> bool {
    value.as_dict().is_some_and(|fields| fields.iter().all(|(key, value)| {
        !key.as_str().is_some_and(|k| k == "uid" || airplay::DISPLAY_UUID_KEYS.contains(&k)) ||
            uuid_text(Some(value)).is_some_and(|id| same_uuid(&id, owner))
    }))
}

fn command_aliases_match(body: &Value, owner: &str) -> bool {
    let Some(fields) = body.as_dict() else { return false; };
    panel_aliases_match(body, owner) &&
        fields.iter().filter(|(k, _)| k.as_str() == Some("params")).count() <= 1 &&
        body.get("params").is_none_or(|p| panel_aliases_match(p, owner))
}

// A CarKit uid can disqualify an ambiguous panel, but cannot on its own
// authorize a type 111 stream without an AirPlay display UUID.
pub(crate) fn mgu_reserved_panel(d: &Value, id: Option<&str>) -> bool {
    if let Some(id) = id { return mgu_auxiliary_uuid(id); }
    d.as_dict().is_some_and(|fields| fields.iter().any(|(key, v)| {
        key.as_str() == Some("uid") && uuid_text(Some(v)).is_some_and(|uid| mgu_auxiliary_uuid(&uid))
    }))
}

// Inferred roles require unambiguous geometry and matching identifiers down
// to the safe area. The regular parser checks the actual pixel bounds.
fn check_panel_fields(raw: &Value, owner: &str) -> Result<(), &'static str> {
    let mut keys = std::collections::HashSet::new();
    for (key, value) in raw.as_dict().ok_or("invalid_dictionary")? {
        let key = key.as_str().ok_or("invalid_key")?;
        if !keys.insert(key) { return Err("duplicate_field"); }
        if (key == "uid" || airplay::DISPLAY_UUID_KEYS.contains(&key)) &&
            !uuid_text(Some(value)).is_some_and(|id| same_uuid(&id, owner)) {
            return Err("uuid_conflict");
        }
    }
    for (name, alias) in [("widthPixels", "pixelWidth"), ("heightPixels", "pixelHeight")] {
        if let (Some(a), Some(b)) = (raw.get(name), raw.get(alias)) {
            if airplay::pixel_value(a) != airplay::pixel_value(b) { return Err("dimension_conflict"); }
        }
    }
    Ok(())
}

// #546: Cockpit+ may omit both roles. Normalize only the authenticated session
// snapshot so selection, URL diagnostics, command routing and SETUP agree.
// Never use display_kind == None as proof that the field was omitted.
pub(crate) fn normalize_mgu_pair(info: &mut Value) -> Result<Option<usize>, &'static str> {
    let Some(displays) = info.get("displays").and_then(Value::as_array) else { return Ok(None); };
    let Some(ic) = displays.iter().position(|d| d.get("type").is_none() &&
        display_uuid(d).is_some_and(|id| same_uuid(&id, BMW_IC_UUID))) else { return Ok(None); };
    if !airplay::mgu_model_compatible(info) { return Err("receiver_model_conflict"); }
    if displays.len() != 2 { return Err("expected_two_displays"); }
    let main = &displays[1 - ic];
    let panel = &displays[ic];
    if main.get("type").is_some() && !matches!(display_kind(main), Some(0 | 110)) {
        return Err("main_type_conflict");
    }
    let main_id = display_uuid(main).ok_or("main_uuid_unavailable")?;
    crate::receiver_ui::validate_screen_uuid(&main_id)?;
    if mgu_auxiliary_uuid(&main_id) { return Err("main_uuid_conflict"); }
    let (w, h) = airplay::read_display_size(main);
    if w < 64 || h < 48 { return Err("main_size_unavailable"); }

    check_panel_fields(main, &main_id)?;
    check_panel_fields(panel, BMW_IC_UUID)?;
    let views = panel.get("viewAreas").and_then(Value::as_array)
        .filter(|views| !views.is_empty()).ok_or("missing_views")?;
    if views.len() > 1 && panel.get("initialViewArea").is_none() { return Err("ambiguous_initial_view"); }
    for view in views {
        check_panel_fields(view, BMW_IC_UUID)?;
        check_panel_fields(view.get("safeArea").ok_or("missing_safe_area")?, BMW_IC_UUID)?;
    }
    let parsed = Display::parse(info, displays, panel)?;
    if parsed.view_areas.iter().any(Option::is_none) { return Err("invalid_alternate_view"); }

    let Value::Dict(fields) = info else { return Err("invalid_info"); };
    let mut lists = fields.iter_mut().filter(|(k, _)| k.as_str() == Some("displays"));
    let Some((_, Value::Array(entries))) = lists.next() else { return Err("invalid_displays"); };
    if lists.next().is_some() { return Err("duplicate_displays"); }
    for (index, entry) in entries.iter_mut().enumerate() {
        if let Value::Dict(fields) = entry {
            if !fields.iter().any(|(k, _)| k.as_str() == Some("type")) {
                fields.push((Value::str("type"), Value::int(if index == ic { 111 } else { 110 })));
            }
        }
    }
    Ok(Some(ic))
}

pub(crate) fn declares_diplay_displays(info: &Value) -> bool {
    declares_display(info, 110, DIPLAY_MAIN_UUID) && declares_display(info, 111, DIPLAY_ALT_UUID)
}

// #594: distinguish an omitted URL from a card/unsupported URL. A suggestion
// nested on a panel is diagnostic only, never authorization to start a stream.
pub(crate) fn hcp3_declarations(info: &Value) -> String {
    fn suggestions(value: &Value) -> &'static str {
        match value.get("altScreenSuggestUIURLs").map(Value::as_array) {
            None => "absent",
            Some(None) => "invalid",
            Some(Some(urls)) if urls.is_empty() => "empty",
            Some(Some(urls)) if urls.iter().filter_map(Value::as_str).any(|u| map_url_options(u).is_some()) => "map",
            _ => "no_map",
        }
    }
    let mut summary = format!("altScreenSuggestUIURLs={}", suggestions(info));
    let panels = info.get("displays").and_then(Value::as_array).into_iter().flatten()
        .filter(|d| display_kind(d) == Some(111));
    for (index, panel) in panels.take(4).enumerate() {
        let mut fields = panel.as_dict().into_iter().flatten().filter(|(k, _)| k.as_str() == Some("initialURL"));
        let initial = match (fields.next().map(|(_, v)| v.as_str()), fields.next()) {
            (_, Some(_)) => "duplicate",
            (None, _) => "absent",
            (Some(None), _) => "invalid",
            (Some(Some("")), _) => "empty",
            (Some(Some(url)), _) if map_url_options(url).is_some() => "map",
            _ => "non_map_or_unsupported",
        };
        summary.push_str(&format!(" type111[{index}].initialURL={initial} panel_suggestions={}", suggestions(panel)));
    }
    summary
}

// A probe has no receiver-selected target. All identifiers, including aliases
// in a view or its safe area, must agree before we offer the first frame.
fn hcp3_panel_matches(panel: &Value, id: &str) -> bool {
    if !display_uuid(panel).is_some_and(|declared| same_uuid(&declared, id)) ||
        check_panel_fields(panel, id).is_err() { return false; }
    let safe_matches = |v: &Value| v.get("safeArea").is_none_or(|safe| check_panel_fields(safe, id).is_ok());
    safe_matches(panel) && panel.get("viewAreas").is_none_or(|areas| areas.as_array().is_some_and(|views|
        views.iter().all(|view| check_panel_fields(view, id).is_ok() && safe_matches(view))))
}

// #659: HCP3 acknowledges altScreen but explicitly returns an empty suggestion
// list. Do not infer the same behavior from an omitted list or a card-only list.
fn hcp3_empty_map_offer(info: &Value, main: &str, instrument: &str) -> bool {
    let Some(fields) = info.as_dict() else { return false; };
    let unique = |name: &str| fields.iter().filter(|(k, _)| k.as_str() == Some(name)).count() == 1;
    if !unique("altScreenSuggestUIURLs") || !unique("displays") ||
        !info.get("altScreenSuggestUIURLs").and_then(Value::as_array).is_some_and(Vec::is_empty) ||
        crate::receiver_ui::validate_screen_uuid(main).is_err() ||
        same_uuid(main, instrument) || mgu_auxiliary_uuid(instrument) { return false; }
    let Some(panels) = info.get("displays").and_then(Value::as_array) else { return false; };
    if panels.len() != 2 { return false; }
    let Some(primary) = panels.iter().find(|d| matches!(display_kind(d), Some(0 | 110))) else { return false; };
    let Some(cluster) = panels.iter().find(|d| display_kind(d) == Some(111)) else { return false; };
    hcp3_panel_matches(primary, main) && hcp3_panel_matches(cluster, instrument) &&
        cluster.get("initialURL").is_none() && cluster.get("altScreenSuggestUIURLs").is_none()
}

pub(crate) fn bmw_suggestion_list(info: &Value) -> String {
    let Some(value) = info.get("altScreenSuggestUIURLs") else { return "absent".into(); };
    let Some(urls) = value.as_array() else { return "invalid_type".into(); };
    let entries: Vec<_> = urls.iter().take(16).map(|entry| match entry.as_str() {
        Some(url) if matches!(url.split('?').next(), Some(MAP_URL | INSTRUMENT_ROOT)) => diagnostic_map_url(url),
        Some(_) => "<other_url>",
        None => "<invalid_type>",
    }).collect();
    format!("count={} first={entries:?}", urls.len())
}

/// Read the receiver's declaration before display filtering. Only known URLs and options may be logged.
pub(crate) fn bmw_initial_urls(info: &Value) -> String {
    fn initial(info: &Value, uuid: &str) -> String {
        let Some(displays) = info.get("displays").and_then(Value::as_array) else { return "displays_unavailable".into(); };
        let mut panels = displays.iter().filter(|d| display_kind(d) == Some(111) &&
            display_uuid(d).is_some_and(|id| same_uuid(&id, uuid)));
        let Some(panel) = panels.next() else { return "display_absent".into(); };
        if panels.next().is_some() { return "duplicate_display".into(); }
        let mut urls = panel.as_dict().into_iter().flatten().filter(|(key, _)| key.as_str() == Some("initialURL"));
        let Some((_, url)) = urls.next() else { return "absent".into(); };
        if urls.next().is_some() { return "duplicate_field".into(); }
        match url.as_str() {
            None => "invalid_type".into(),
            Some("") => "empty".into(),
            Some(url) if parse_map_url(url, false).is_some() => url.to_owned(),
            Some(url) if matches!(url.split('?').next(), Some(MAP_URL | INSTRUMENT_ROOT)) => "instrument_url_unknown_options".into(),
            _ => "other".into(),
        }
    }
    format!("IC.initialURL={} Stage.initialURL={}", initial(info, BMW_IC_UUID), initial(info, BMW_STAGE_UUID))
}

const KAMGURGUL_IC: &str = "b7e6c5a0-2222-4000-8000-000000000002";
const MHI2Q_IC: &str = "C1057E12-A0D1-4E20-B0C0-1057E12A0D10";

// The connection still uses HyperCar's generic wire profile. Only opt in via the
// selected Android session, never by a receiver-supplied product name.
fn mhi2q_fps() -> i32 {
    crate::TRANSCODER_BRIDGE.read().clone().and_then(|bridge| crate::with_env(|env|
        env.call_method(bridge.as_obj(), "mhi2qClusterFps", "()I", &[])?.i()))
        .filter(|fps| matches!(fps, 15 | 30)).unwrap_or(0)
}

fn mhi2q_legacy_main(displays: &[Value]) -> bool {
    // A missing key is allowed for stock210. A malformed type or conflicting
    // UUID, extra screen, empty ID or duplicate ID remains a hard rejection.
    if displays.len() != 2 { return false; }
    let Some(main) = displays.iter().find(|d| d.get("type").is_none()) else { return false; };
    // luka-dev places both keys in the same object for AirPlay and CarKit.
    // Check every uid explicitly, as the generic AirPlay reader ignores this alias.
    let consistent = |d: &Value, id: &str| d.as_dict().is_some_and(|fields|
        fields.iter().filter(|(k,_)| k.as_str() == Some("uid"))
            .all(|(_,v)| uuid_text(Some(v)).is_some_and(|s| same_uuid(&s,id))));
    let Some(uuid) = display_uuid(main) else { return false; };
    let Some(panel) = displays.iter().find(|d| display_kind(d) == Some(111)) else { return false; };
    let Some(id) = display_uuid(panel) else { return false; };
    let known = |s: &str| same_uuid(s, MHI2Q_IC) || same_uuid(s, KAMGURGUL_IC);
    let map = panel.get("initialURL").and_then(Value::as_str).and_then(map_url_options).is_some() ||
        panel.get("altScreenSuggestUIURLs").and_then(Value::as_array)
            .is_some_and(|urls| urls.iter().filter_map(Value::as_str).any(|u| map_url_options(u).is_some()));
    consistent(main, &uuid) && consistent(panel, &id) && !same_uuid(&uuid, &id) &&
        !known(&uuid) && !same_uuid(&id, BMW_IC_UUID) && !same_uuid(&id, BMW_STAGE_UUID) &&
        crate::receiver_ui::validate_screen_uuid(&uuid).is_ok() &&
        crate::receiver_ui::validate_screen_uuid(&id).is_ok() && (known(&id) || map)
}

fn self_map_rate(uuid: &str, bmw: bool, peer_max: i32, mhi2q: i32) -> i32 {
    let limit = if bmw || same_uuid(uuid, BMW_IC_UUID) ||
        mhi2q == 30 { 30 } else { 15 };
    peer_max.clamp(1, limit)
}

impl Display {
    fn slot(&self, connection: i64, hcp3: bool) -> InstrumentSlot<'_> {
        InstrumentSlot { uuid: &self.uuid, connection, strict: self.id9_dual_panel || hcp3 }
    }

    #[cfg(test)]
    pub(crate) fn declared(info: &Value) -> Option<Self> {
        let mut candidates = Self::candidates(info);
        (candidates.len() == 1).then(|| candidates.remove(0))
    }

    fn candidates(info: &Value) -> Vec<Self> {
        Self::inspect_candidates(info, |_, _, _| {})
    }

    fn inspect_candidates(info: &Value, inspect: impl FnMut(usize, &Value, Result<&Self, &str>)) -> Vec<Self> {
        Self::inspect_for_session(info, inspect, mhi2q_fps)
    }

    fn inspect_for_session(info: &Value, mut inspect: impl FnMut(usize, &Value, Result<&Self, &str>),
                           selected_fps: impl FnOnce() -> i32) -> Vec<Self> {
        let Some(displays) = info.get("displays").and_then(Value::as_array) else { return Vec::new(); };
        let has_main = displays.iter().any(|d| matches!(display_kind(d), Some(110 | 0)) && display_uuid(d).is_some());
        let legacy = !has_main && mhi2q_legacy_main(displays) && selected_fps() > 0;
        if legacy { crate::emit_log("MHI2Q: accepted stock210 main UUID without type"); }
        let has_main = has_main || legacy;
        displays.iter().filter(|d| display_kind(d) == Some(111)).enumerate().filter_map(|(index, d)| {
            let candidate = if has_main { Self::parse(info, displays, d) } else { Err("main_display_uuid_unavailable") };
            inspect(index, d, candidate.as_ref().map_err(|reason| *reason));
            candidate.ok()
        }).collect()
    }

    fn parse(info: &Value, displays: &[Value], d: &Value) -> Result<Self, &'static str> {
        let uuid = display_uuid(d).ok_or("uuid_unavailable")?;
        if same_uuid(&uuid, BMW_STAGE_UUID) { return Err("bmw_stage"); }
        Self::parse_panel(info, displays, d, uuid)
    }

    fn parse_panel(info: &Value, displays: &[Value], d: &Value, uuid: String) -> Result<Self, &'static str> {
        crate::receiver_ui::validate_screen_uuid(&uuid)?;
        if displays.iter().filter(|d| display_uuid(d).is_some_and(|s| same_uuid(&s, &uuid))).count() != 1 {
            return Err("uuid_duplicate");
        }
        let w = airplay::pixel_dimension(d, "widthPixels", "pixelWidth").ok_or("width_pixels_unavailable")?;
        let h = airplay::pixel_dimension(d, "heightPixels", "pixelHeight").ok_or("height_pixels_unavailable")?;
        if !(64..=16384).contains(&w) || !(48..=16384).contains(&h) { return Err("dimensions_out_of_range"); }
        // The canvas stays constant while the receiver selects another declared viewport.
        let (width, height) = (w as i32, h as i32);
        let rect = |r: &Value| -> Option<[i64; 4]> {
            let coordinate = |field| match r.get(field) { None => Some(0), Some(v) => airplay::pixel_value(v) };
            let box_ = [coordinate("originXPixels")?, coordinate("originYPixels")?,
                airplay::pixel_dimension(r, "widthPixels", "pixelWidth")?,
                airplay::pixel_dimension(r, "heightPixels", "pixelHeight")?];
            let [x,y,rw,rh] = box_;
            (x >= 0 && y >= 0 && rw > 0 && rh > 0 && rw <= w && rh <= h && x <= w-rw && y <= h-rh).then_some(box_)
        };
        let view_area = |view: &Value| {
            if view.get("displayUUID").is_some() && !uuid_text(view.get("displayUUID")).is_some_and(|s| same_uuid(&s,&uuid)) {
                return Err("initial_view_uuid_mismatch");
            }
            let viewport = rect(view).ok_or("initial_view_invalid_rect")?;
            if viewport[2] < 64 || viewport[3] < 48 { return Err("initial_view_too_small"); }
            let safe = if let Some(raw) = view.get("safeArea") {
                let safe = rect(raw).ok_or("initial_view_invalid_safe_area_rect")?;
                if safe[0] < viewport[0] || safe[1] < viewport[1] || safe[0]+safe[2] > viewport[0]+viewport[2]
                    || safe[1]+safe[3] > viewport[1]+viewport[3] { return Err("initial_view_safe_area_outside_view"); }
                safe
            } else { viewport };
            let safe = safe.map(|value| value as i32);
            // A receiver can declare only a narrow vehicle positioning strip. Keep
            // its exact coordinates separate from the drawable map viewport.
            (safe[2] >= 8 && safe[3] >= 16)
                .then_some(ViewSafeArea { safe, background: viewport.map(|value| value as i32) })
                .ok_or("initial_view_safe_area_too_small")
        };
        let areas: Vec<_> = match d.get("viewAreas") {
            Some(areas) => areas.as_array().ok_or("view_areas_invalid_type")?.iter().map(view_area).collect(),
            None => Vec::new(),
        };
        let full = [0, 0, width, height];
        let full_area = ViewSafeArea { safe: full, background: full };
        let area = match d.get("initialViewArea") {
            Some(value) if areas.is_empty() && value.as_int() == Some(0) => full_area,
            Some(value) => {
                let index = value.as_int().and_then(|index| usize::try_from(index).ok())
                    .ok_or("initial_view_index_invalid")?;
                (*areas.get(index).ok_or("initial_view_index_out_of_range")?)?
            }
            None if areas.is_empty() => full_area,
            None => areas.iter().find_map(|area| area.ok()).ok_or("no_valid_view_area")?,
        };
        let mut urls = d.as_dict().ok_or("display_invalid_type")?.iter()
            .filter(|(key, _)| key.as_str() == Some("initialURL"));
        let initial_url = urls.next().and_then(|(_, value)| value.as_str());
        let duplicate = urls.next().is_some();
        let initial_map = initial_url.filter(|_| !duplicate).and_then(map_url_options);
        // An explicit card (or ambiguous selection) must not be replaced by a map
        // probe just because altScreenSuggestUIURLs also advertises a map.
        let initial_other_content = duplicate || initial_map.is_none() && initial_url.is_some_and(|url| !url.is_empty());
        let suggest_url = info.get("altScreenSuggestUIURLs").and_then(Value::as_array)
            .and_then(|urls| urls.iter().filter_map(Value::as_str).find(|url| map_url_options(url).is_some()))
            .map(str::to_owned);
        let fps_limit = if same_uuid(&uuid, BMW_IC_UUID) { 5 } else { 2 };
        let declared_fps = airplay::display_max_fps(d).map(|fps| fps.clamp(1, 60) as i32);
        Ok(Self {
            uuid, width, height, safe: area.safe, background: area.background,
            view_areas: areas.into_iter().map(Result::ok).collect(),
            initial_appearance: crate::receiver_ui::declared_appearance(d),
            encoder_fps: declared_fps.unwrap_or(fps_limit as i32).min(fps_limit as i32),
            declared_max_fps: declared_fps,
            initial_map, initial_other_content, suggest_urls: suggest_url.into_iter().collect(), bmw_instrument: false,
            id9_dual_panel: false,
        })
    }

    pub(crate) fn source_available(&self) -> bool {
        let Some(bridge) = crate::TRANSCODER_BRIDGE.read().clone() else { return false; };
        crate::with_env(|env| env.call_method(bridge.as_obj(),"clusterMapAvailable","(II)Z",
            &[self.width.into(), self.height.into()])?.z()).unwrap_or(false)
    }
}

fn candidate_diagnostic(index: usize, display: &Value, candidate: Result<&Display, &str>) -> String {
    fn number(value: Option<&Value>) -> String {
        match value {
            Some(value) => airplay::pixel_value(value).map_or_else(|| "invalid".into(), |number| number.to_string()),
            None => "absent".into(),
        }
    }
    fn rectangle(value: &Value) -> String {
        if value.as_dict().is_none() { return "invalid".into(); }
        let [x, y, w, h] = ["originXPixels", "originYPixels", "widthPixels", "heightPixels"]
            .map(|key| number(value.get(key).or_else(|| match key {
                "widthPixels" => value.get("pixelWidth"), "heightPixels" => value.get("pixelHeight"), _ => None,
            })));
        format!("({x},{y},{w},{h})")
    }
    let uuid_field = match airplay::DISPLAY_UUID_KEYS.into_iter().find_map(|key| display.get(key)) {
        Some(Value::String(_)) => "string",
        Some(Value::Data(bytes)) if bytes.len() == 16 => "bytes16",
        Some(Value::Data(_)) => "invalid_bytes",
        Some(Value::Int(_)) => "integer",
        Some(Value::Uid(_)) => "uid",
        Some(_) => "invalid",
        None => "absent",
    };
    let initial = display.get("initialViewArea");
    let raw_areas = display.get("viewAreas");
    let areas = raw_areas.and_then(Value::as_array);
    let view_count = match areas {
        Some(areas) => areas.len().to_string(),
        None if raw_areas.is_some() => "invalid".into(),
        None => "absent".into(),
    };
    let mut line = format!("type111[{index}] uuid_field={uuid_field} widthPixels={} heightPixels={} initialViewArea={} viewAreas={view_count}",
        number(display.get("widthPixels").or_else(|| display.get("pixelWidth"))),
        number(display.get("heightPixels").or_else(|| display.get("pixelHeight"))), number(initial));
    line.push_str(&format!(" maxFPS={}", airplay::display_max_fps(display)
        .map_or_else(|| number(display.get("maxFPS")), |fps| fps.to_string())));
    // Use the selected view when supplied. Bound output and never dump raw plist strings.
    let view_index = initial.and_then(Value::as_int).and_then(|index| usize::try_from(index).ok()).unwrap_or(0);
    if let Some(view) = areas.and_then(|areas| areas.get(view_index)) {
        let safe = view.get("safeArea").map_or_else(|| "absent".into(), rectangle);
        line.push_str(&format!(" view[{view_index}]={} safeArea={safe}", rectangle(view)));
    }
    match candidate {
        Ok(display) => line.push_str(&format!(" candidate=valid canvas={}x{} initial_map={} suggest_urls={}",
            display.width, display.height, display.initial_map.is_some(), display.suggest_urls.len())),
        Err(reason) => line.push_str(&format!(" rejected={reason}")),
    }
    line
}

/// The initial SETUP advertises what the phone can produce. Only the receiver's
/// authenticated, post-SETUP declaration can identify a stream to open.
pub(crate) enum Offer {
    AwaitingDisplays,
    // Early Stage identity is a veto only. It never authorizes an IC stream.
    Id9Stage(String),
    Declared(Display),
    BmwInstrument,
}

pub(crate) fn alt_screen_enabled(reply: &Value) -> bool {
    reply.get("enabledFeatures").and_then(Value::as_array)
        .is_some_and(|features| features.iter().any(|feature| feature.as_str() == Some("altScreen")))
}

// #372: infer the IDC23 instrument only alongside a complementary main-sized Stage.
fn is_idc23(info: &Value) -> bool {
    info.get("model").and_then(Value::as_str)
        .is_some_and(|model| model.starts_with("IDC23-") && model.contains("-BMW-")) &&
        info.get("manufacturer").is_none_or(|v| v.as_str() == Some("BMW"))
}

// #654 / #657: ID9 has the same IC and inset Stage on multiple models.
// Recognize the geometry in this session rather than allowlisting car names.
const ID9_IC_SAFE: [i32; 4] = [814,188,612,526];
const ID9_STAGE_VIEW: [i32; 4] = [894,84,1922,716];

fn id9_instrument_layout(d: &Display) -> bool {
    (d.width, d.height) == (2240, 896) && d.background == [0,0,2240,896] && d.safe == ID9_IC_SAFE
}

fn id9_inset_stage(d: &Display) -> bool {
    (d.width, d.height) == (2880, 960) && d.background == ID9_STAGE_VIEW && d.safe == [896,84,1918,716]
}

// Any selectable Stage viewport rules out sending video to this UUID. Only
// the exact single-view pair below is strong enough to infer an IC.
fn id9_stage_panel(d: &Display) -> bool {
    (d.width, d.height) == (2880, 960) &&
        d.view_areas.iter().flatten().any(|v| v.background == ID9_STAGE_VIEW)
}

fn matches_id9_rect(raw: &Value, rect: [i32; 4]) -> bool {
    [raw.get("originXPixels").and_then(airplay::pixel_value),
     raw.get("originYPixels").and_then(airplay::pixel_value),
     airplay::pixel_dimension(raw, "widthPixels", "pixelWidth"),
     airplay::pixel_dimension(raw, "heightPixels", "pixelHeight")] == rect.map(|v| Some(i64::from(v)))
}

fn has_id9_stage_view(entry: &Value) -> bool {
    entry.get("viewAreas").and_then(Value::as_array).is_some_and(|views|
        views.iter().any(|view| matches_id9_rect(view, ID9_STAGE_VIEW)))
}

// Never promote either known auxiliary geometry to the main display merely
// because a receiver put it first or omitted its type in an early /info.
pub(crate) fn id9_auxiliary_layout(entry: &Value) -> bool {
    match airplay::read_display_size(entry) {
        (2880, 960) => has_id9_stage_view(entry),
        (2240, 896) => entry.get("viewAreas").and_then(Value::as_array).is_some_and(|views|
            views.iter().any(|view| view.get("safeArea").is_some_and(|safe| matches_id9_rect(safe, ID9_IC_SAFE)))),
        _ => false,
    }
}

// The first /info may not even list the main display yet.
fn early_id9_stage(info: &Value) -> Option<String> {
    let entries = info.get("displays")?.as_array()?;
    let mut stages = entries.iter().filter(|d| display_kind(d) == Some(111) &&
        (has_id9_stage_view(d) || display_uuid(d).is_some_and(|id| same_uuid(&id, BMW_STAGE_UUID))));
    let raw = stages.next()?;
    if stages.next().is_some() { return None; }
    let id = display_uuid(raw)?;
    if same_uuid(&id, BMW_IC_UUID) { return None; }
    check_panel_fields(raw, &id).ok()?;
    // A fixed Stage may initially have only a type and UUID. It is still
    // excluded, and the authenticated declaration must supply the geometry.
    if same_uuid(&id, BMW_STAGE_UUID) && raw.get("viewAreas").is_none() &&
        entries.iter().filter(|d| display_kind(d) == Some(111)).count() == 1 {
        return Some(id);
    }
    let panel = Display::parse_panel(info, entries, raw, id).ok()?;
    id9_stage_panel(&panel).then_some(panel.uuid)
}

// A malformed or untyped IC can disappear from the parsed candidates. The
// remaining Stage must never inherit the global map URL as a single display.
fn has_id9_inset_panel(info: &Value, candidates: &[Display]) -> bool {
    let Some(entries) = info.get("displays").and_then(Value::as_array) else { return false; };
    // A 2240x896 canvas alone also occurs on ordinary single-instrument ID9
    // systems. Only guard the incomplete pair when a third screen is present.
    entries.iter().any(has_id9_stage_view) || entries.len() >= 3 && candidates.iter().any(id9_instrument_layout) ||
        info.as_dict().is_some_and(|fields| fields.iter().filter(|(key, _)| key.as_str() == Some("displays")).count() > 1)
}

// Check raw declarations before using the filtered candidate list. In
// particular, the fixed Stage UUID is deliberately absent from that list.
// A conflict must also prevent an explicit showUI from selecting the survivor.
fn check_id9_roles(info: &Value, candidates: &mut Vec<Display>, early_stage: Option<&str>) -> Result<(), &'static str> {
    let fields = info.as_dict().ok_or("invalid_info")?;
    if fields.iter().filter(|(key, _)| key.as_str() == Some("model")).count() > 1 {
        return Err("ambiguous_model");
    }
    if fields.iter().filter(|(key, _)| key.as_str() == Some("manufacturer")).count() > 1 {
        return Err("ambiguous_manufacturer");
    }
    if info.get("manufacturer").is_some_and(|v| v.as_str() != Some("BMW")) { return Err("manufacturer_conflict"); }
    if fields.iter().filter(|(k, _)| k.as_str() == Some("displays")).count() != 1 {
        return Err("ambiguous_displays");
    }
    let entries = info.get("displays").and_then(Value::as_array).ok_or("invalid_displays")?;
    if entries.iter().filter(|entry| matches!(display_kind(entry), Some(0 | 110))).count() != 1 {
        return Err("ambiguous_main");
    }
    let mut ids = Vec::<String>::new();
    let mut fixed_stage = None;
    for entry in entries {
        // Even a dynamic UUID may be the instrument. Ignoring an untyped
        // panel would leave Stage as the sole target for a global map URL.
        let role = display_kind(entry).ok_or("ambiguous_display_type")?;
        if !matches!(role, 0 | 110 | 111) {
            if id9_auxiliary_layout(entry) { return Err("auxiliary_wrong_type"); }
            continue;
        }
        if ids.len() >= 3 { return Err("ambiguous_displays"); }
        let id = display_uuid(entry).ok_or("invalid_uuid")?;
        crate::receiver_ui::validate_screen_uuid(&id)?;
        if ids.iter().any(|seen| same_uuid(seen, &id)) { return Err("uuid_duplicate"); }
        check_panel_fields(entry, &id)?;
        if let Some(views) = entry.get("viewAreas").and_then(Value::as_array) {
            for view in views {
                check_panel_fields(view, &id)?;
                if let Some(safe) = view.get("safeArea") { check_panel_fields(safe, &id)?; }
            }
        }
        if role != 111 {
            if mgu_auxiliary_uuid(&id) || early_stage.is_some_and(|stage| same_uuid(&id, stage)) ||
                id9_auxiliary_layout(entry) { return Err("main_uuid_conflict"); }
            if !matches!(airplay::pixel_dimension(entry, "widthPixels", "pixelWidth"), Some(64..=16384)) ||
                !matches!(airplay::pixel_dimension(entry, "heightPixels", "pixelHeight"), Some(48..=16384)) {
                return Err("invalid_main_canvas");
            }
        } else {
            let panel: &Display = if same_uuid(&id, BMW_STAGE_UUID) {
                // The ordinary parser excludes the fixed Stage. Validate it
                // before using it to corroborate an instrument nonetheless.
                fixed_stage.insert(Display::parse_panel(info, entries, entry, id.clone())?)
            } else {
                candidates.iter().find(|d| same_uuid(&d.uuid, &id)).ok_or("invalid_auxiliary_panel")?
            };
            if panel.view_areas.iter().any(Option::is_none) { return Err("invalid_auxiliary_view"); }
            if (has_id9_stage_view(entry) || early_stage.is_some_and(|stage|
                !same_uuid(stage, BMW_STAGE_UUID) && same_uuid(&id, stage))) &&
                !id9_stage_panel(panel) {
                return Err("stage_uuid_layout_conflict");
            }
        }
        ids.push(id);
    }
    // Check unrelated entries after collecting all three IDs. An invalid
    // alias makes display_uuid() return None and would bypass duplicate checks.
    for entry in entries.iter().filter(|d| !matches!(display_kind(d), Some(0 | 110 | 111))) {
        if entry.as_dict().is_some_and(|fields| fields.iter().any(|(key, value)| {
            key.as_str().is_some_and(|k| k == "uid" || airplay::DISPLAY_UUID_KEYS.contains(&k)) &&
                uuid_text(Some(value)).is_some_and(|id| mgu_auxiliary_uuid(&id) ||
                    ids.iter().any(|seen| same_uuid(seen, &id)))
        })) { return Err("reserved_uuid_wrong_type"); }
    }
    candidates.extend(fixed_stage);
    if candidates.iter().filter(|d| id9_stage_panel(d)).count() > 1 ||
        candidates.iter().filter(|d| id9_instrument_layout(d)).count() > 1 {
        return Err("ambiguous_auxiliary_roles");
    }
    // Older IDC23 pairs use the viewport itself as the safe area and have
    // different IC dimensions. Keep their original complementary-view rule.
    let legacy_ic = || is_idc23(info).then(|| idc23_instrument(info, candidates, true, false)).flatten();
    for panel in candidates.iter() {
        if same_uuid(&panel.uuid, BMW_IC_UUID) && (candidates.len() > 1 || id9_stage_panel(panel)) &&
            !id9_instrument_layout(panel) &&
            !legacy_ic().is_some_and(|id| same_uuid(&id, &panel.uuid)) {
            return Err("instrument_uuid_layout_conflict");
        }
        if same_uuid(&panel.uuid, BMW_STAGE_UUID) && !id9_stage_panel(panel) &&
            !legacy_ic().is_some_and(|id| !same_uuid(&id, &panel.uuid)) {
            return Err("stage_uuid_layout_conflict");
        }
    }
    Ok(())
}

fn idc23_instrument(info: &Value, candidates: &[Display], regular: bool, id9_inset: bool) -> Option<String> {
    let entries = info.get("displays")?.as_array()?;
    let mut mains = entries.iter().filter(|d| display_kind(d) == Some(110) || id9_inset && display_kind(d) == Some(0));
    let main = mains.next()?;
    if mains.next().is_some() || entries.iter().filter(|d| display_kind(d) == Some(111)).any(|d|
        d.get("initialURL").is_some_and(|url| url.as_str() != Some("")) ||
        d.get("viewAreas").and_then(Value::as_array).is_none_or(|views|
            views.len() != 1 || views[0].get("safeArea").is_none())) { return None; }
    let [a, b] = candidates else { return None; };
    let full = |d: &Display| d.background == [0, 0, d.width, d.height];
    let (ic, stage) = match (full(a), full(b)) {
        (true, false) => (a, b),
        (false, true) => (b, a),
        _ => return None,
    };
    let [x,y,w,h] = ic.safe;
    let [sx,sy,sw,sh] = stage.background;
    let inset_stage = id9_inset && id9_inset_stage(stage) && entries.len() == 3 && id9_instrument_layout(ic) &&
        !ic.initial_other_content && !stage.initial_other_content;
    (x > 0 && y > 0 && x+w < ic.width && y+h < ic.height &&
        (regular && display_kind(main) == Some(110) && stage.safe == stage.background || inset_stage) &&
        sx > 0 && sy > 0 && sw < stage.width && sh < stage.height &&
        airplay::pixel_dimension(main, "widthPixels", "pixelWidth")? == i64::from(stage.width) &&
        airplay::pixel_dimension(main, "heightPixels", "pixelHeight")? == i64::from(stage.height)).then(|| ic.uuid.clone())
}

impl Offer {
    pub(crate) fn prepare(info: &Value, encrypted: bool, minimal_profile: bool, bmw_mgu: bool, id9_instrument: bool) -> Option<Self> {
        Self::prepare_with_sources(info, encrypted, minimal_profile, bmw_mgu, id9_instrument, Display::source_available, Self::source_capable)
    }

    fn prepare_with_sources(info: &Value, encrypted: bool, minimal_profile: bool, bmw_mgu: bool, id9_instrument: bool,
        display_available: impl Fn(&Display) -> bool, source_capable: impl Fn() -> bool) -> Option<Self> {
        if !encrypted { return None; }
        let mut candidates = Display::candidates(info);
        // A partial early declaration may contain just the Stage. Its canvas
        // need not be encodable. Check the actual IC at attachment as usual.
        if let Some(stage) = id9_instrument.then(|| early_id9_stage(info)).flatten() {
            let available = match candidates.iter().find(|d| !same_uuid(&d.uuid, &stage)) {
                Some(ic) => display_available(ic),
                None => source_capable(),
            };
            return available.then_some(Self::Id9Stage(stage));
        }
        if let Some(display) = candidates.iter().find(|display| same_uuid(&display.uuid, BMW_IC_UUID)) {
            return display_available(display).then_some(Self::BmwInstrument);
        }
        if candidates.len() == 1 {
            let display = candidates.remove(0);
            return display_available(&display).then_some(Self::Declared(display));
        } else if !candidates.is_empty() {
            return candidates.iter().any(display_available).then_some(Self::AwaitingDisplays);
        }
        // Minimal bootstrap profiles can negotiate an explicitly advertised display,
        // but keep their proven startup when the receiver has not advertised one.
        if minimal_profile {
            let announced_map = info.get("altScreenSuggestUIURLs").and_then(Value::as_array)
                .is_some_and(|urls| urls.iter().filter_map(Value::as_str).any(|url| map_url_options(url).is_some()));
            let invalid_auxiliary = info.get("displays").is_some_and(|value|
                value.as_array().is_none_or(|displays| displays.iter().any(|display| display_kind(display) == Some(111))));
            return (announced_map && !invalid_auxiliary && source_capable()).then_some(Self::AwaitingDisplays);
        }
        if bmw_mgu { return source_capable().then_some(Self::BmwInstrument); }
        // Some receivers return 455 or omit the complete display list at this stage.
        // A malformed or ambiguous explicit auxiliary declaration is never an invitation.
        if let Some(value) = info.get("displays") {
            if value.as_array()?.iter().any(|d| display_kind(d) == Some(111)) { return None; }
        }
        source_capable().then_some(Self::AwaitingDisplays)
    }

    fn source_capable() -> bool {
        crate::TRANSCODER_BRIDGE.read().clone().is_some_and(|bridge|
            crate::with_env(|env| env.call_method(bridge.as_obj(), "clusterMapCapable", "()Z", &[])?.z()) == Some(true))
    }

    pub(crate) fn advertises_bmw_urls(&self, info: &Value) -> bool {
        if matches!(self, Self::Id9Stage(_)) { return declares_display(info, 111, BMW_IC_UUID); }
        if !matches!(self, Self::BmwInstrument) { return false; }
        if declares_display(info, 111, BMW_IC_UUID) || declares_display(info, 111, BMW_STAGE_UUID) { return true; }
        !(airplay::is_diplay_receiver(info) || declares_diplay_displays(info))
    }

    #[cfg(test)]
    pub(crate) fn resolve(&self, info: &Value, reply: &Value) -> Option<Vec<Display>> {
        self.resolve_with_diagnostics(info, reply, false, |_| {})
    }

    pub(crate) fn resolve_with_diagnostics(&self, info: &Value, reply: &Value, id9_instrument: bool,
        mut trace: impl FnMut(String)) -> Option<Vec<Display>> {
        if !alt_screen_enabled(reply) {
            trace("rejected=peer_did_not_enable_alt_screen".into());
            return None;
        }
        let mut aux_count = 0;
        let mut displays = Display::inspect_candidates(info, |index, raw, candidate| {
            aux_count += 1;
            if index < 4 { trace(candidate_diagnostic(index, raw, candidate)); }
        });
        if aux_count == 0 {
            let reason = match info.get("displays") {
                None => "displays_absent",
                Some(value) if value.as_array().is_none() => "displays_invalid_type",
                Some(_) => "no_type111_display",
            };
            trace(format!("rejected={reason}"));
        } else if aux_count > 4 {
            trace(format!("type111_count={aux_count} detail_limit=4 valid_candidates={}", displays.len()));
        }
        // An authenticated IC declaration selects MGU firmware behavior. Other
        // receivers under the same profile use their own declared map and UUID.
        let keeps_early_target = !matches!(self, Self::Declared(early) if !same_uuid(&early.uuid, BMW_IC_UUID));
        let idc23 = is_idc23(info);
        // Neither the legacy fixed IC UUID nor the dynamic layout can safely
        // authorize a stream if they identify different displays.
        let early_stage = match self { Self::Id9Stage(id) => Some(id.as_str()), _ => None };
        let id9_inset = id9_instrument && (has_id9_inset_panel(info, &displays) || early_stage.is_some());
        if id9_inset {
            if let Err(reason) = check_id9_roles(info, &mut displays, early_stage) {
                trace(format!("rejected=id9_{reason}"));
                return None;
            }
        }
        // A partial early /info can advertise only Stage. The authenticated
        // three-screen layout takes precedence over that provisional offer.
        let regular = idc23 && matches!(self, Self::AwaitingDisplays | Self::Id9Stage(_));
        let inferred = if aux_count == 2 && (regular || id9_inset) {
            idc23_instrument(info, &displays, regular, id9_inset)
        } else { None };
        if id9_inset {
            // A slightly different viewport does not justify auto-selection.
            // With a verified IC, never route an explicit show to the other
            // 2880x960 canvas just because it missed the exact Stage match.
            let known_ic = displays.iter().any(id9_instrument_layout);
            displays.retain(|d| !id9_stage_panel(d) && !same_uuid(&d.uuid, BMW_STAGE_UUID) &&
                !(known_ic && (d.width, d.height) == (2880,960)));
            for d in &mut displays { d.id9_dual_panel = true; }
            if displays.is_empty() { trace("rejected=id9_no_instrument_alongside_stage".into()); }
        }
        let target = ((keeps_early_target || id9_inset) && declares_display(info, 111, BMW_IC_UUID))
            .then_some(BMW_IC_UUID).or(inferred.as_deref());
        if let Some(target) = target {
            displays.retain(|display| same_uuid(&display.uuid, target));
            let use_firmware_url = info.get("altScreenSuggestUIURLs").is_none();
            for display in &mut displays {
                // BMW's ICDisplay compares incoming suggestions with its configured URLs.
                // Continuous streaming still requires the IC's own showUI.
                display.initial_map = None;
                display.bmw_instrument = true;
                display.suggest_urls.clear();
                if use_firmware_url {
                    display.suggest_urls.extend([INSTRUMENT_ROOT.to_owned(), MAP_URL.to_owned()]);
                } else if let Some(urls) = info.get("altScreenSuggestUIURLs").and_then(Value::as_array) {
                    for url in urls.iter().filter_map(Value::as_str) {
                        // ICDisplay compares bare paths byte for byte. HUD options belong to showUI.
                        if map_url_options(url).is_none() { continue; }
                        let path = url.split('?').next().unwrap_or(url);
                        if !display.suggest_urls.iter().any(|seen| seen == path) {
                            display.suggest_urls.push(path.to_owned());
                        }
                    }
                }
            }
            crate::emit_log(&format!("CLUSTER: authenticated IC uuid={target} source={} confirmed={} firmware_map_suggestion={} stage_session=unsupported",
                if inferred.is_some() { "idc23_layout" } else { "uuid" }, !displays.is_empty(), !displays.is_empty() && use_firmware_url));
            if displays.is_empty() { trace("rejected=bmw_instrument_candidate_missing".into()); }
            return (!displays.is_empty()).then_some(displays);
        }
        // Multiple declared targets must wait for the receiver's UUID, even if only one
        // encoder is available or the early offer identified a single candidate.
        let multiple = info.get("displays").and_then(Value::as_array).is_some_and(|entries|
            entries.iter().filter(|d| display_kind(d) == Some(111)).count() > 1);
        if multiple {
            // Global URLs cannot identify which IDC23 panel owns the map. Do not
            // suggest the first one even if only one of the declarations parsed.
            for display in &mut displays {
                display.initial_map = None;
                if idc23 || id9_inset { display.suggest_urls.clear(); }
            }
            if idc23 || id9_inset { trace("idc23_layout=ambiguous awaiting_receiver_uuid=true".into()); }
        } else if let Self::Declared(early) = self {
            displays.retain(|display| {
                let rejection = if !same_uuid(&early.uuid, &display.uuid) {
                    "early_display_uuid_mismatch"
                } else if (early.width, early.height) != (display.width, display.height) {
                    "early_display_canvas_mismatch"
                } else if early.safe != display.safe && !early.view_areas.iter().map(|area| area.map(|area| area.safe))
                    .eq(display.view_areas.iter().map(|area| area.map(|area| area.safe))) {
                    "early_display_view_mismatch"
                } else {
                    return true;
                };
                trace(format!("rejected={rejection} early_canvas={}x{} session_canvas={}x{}",
                    early.width, early.height, display.width, display.height));
                false
            });
        }
        (!displays.is_empty()).then_some(displays)
    }
}

struct Encoder(GlobalRef, Option<Arc<tokio::sync::Semaphore>>);
enum Sample { First(u8), Next(bool, u8), Clear(bool) }

struct MapFrame {
    bytes: Vec<u8>,
    options_revision: u64,
    guidance: u64,
    sampled_at: Instant,
    keyframe: u64,
}
impl MapFrame {
    fn expired(&self) -> bool { self.sampled_at.elapsed() >= Duration::from_secs(1) }

    fn is_current(&self, options_revision: u64, guidance: u64) -> bool {
        self.options_revision == options_revision && self.guidance == guidance && !self.expired()
    }
}

// A failed capture may be cleared only on the viewport where it failed.
// Distance/ETA updates within a scene must not restart this timeout.
#[derive(Default)]
struct MapCaptureLoss {
    view: Option<(u64, u64, u64)>,
    since: Option<Instant>,
    cleared: bool,
}

impl MapCaptureLoss {
    fn select(&mut self, card: u64, scene: u64, options: u64) {
        let view = (card, scene, options);
        if self.view != Some(view) {
            *self = Self { view: Some(view), ..Self::default() };
        }
    }

    fn due(&self, now: Instant) -> bool {
        !self.cleared && self.since.is_some_and(|at| now.saturating_duration_since(at) >= Duration::from_secs(2))
    }
}

#[derive(Clone, Copy, Default, PartialEq, Eq)]
enum MapRecovery {
    #[default]
    None,
    Permission,
    Binding,
    CarWithDisplay,
}

#[derive(Clone, Copy, Default)]
struct MapStatus { round: u64, active: bool, ready: bool, card: u64, guidance: u64, scene: u64, recovery: MapRecovery, permission_revision: u64, content_window: bool }
impl MapStatus {
    fn ready_round(self) -> Option<u64> { (self.active && self.ready).then_some(self.round) }
}
// A grant can arrive at the deadline before the observer publishes its verified
// window. Allow only the normal binding interval after that, anchored to the
// original loss. Losing permission again cannot extend either deadline.
#[derive(Default)]
struct MapRebindWait {
    since: Option<tokio::time::Instant>,
    service: bool,
    carwith: bool,
    grace_grant: Option<u64>,
    amap_window: AmapWindowCheck,
}

#[derive(Default, PartialEq, Eq)]
enum AmapWindowCheck {
    #[default]
    None,
    Unverified,
    FinalAttempt,
}

impl MapRebindWait {
    fn until_live_frame(&self) -> bool { self.service || self.carwith }

    fn window_missed(&mut self, started: tokio::time::Instant, live_amap: bool) {
        self.carwith = true;
        self.since.get_or_insert(started);
        if self.amap_window != AmapWindowCheck::FinalAttempt {
            self.amap_window = if live_amap { AmapWindowCheck::Unverified } else { AmapWindowCheck::None };
        }
    }

    // A timed-out verifier may release its permit on the last poll. Its result
    // cannot authorize a frame. Allow one fresh sample and proof on the same
    // allocation, without restarting the 20s clock or extending permission loss.
    fn final_poll_end(&self, map: MapStatus) -> Option<tokio::time::Instant> {
        if self.amap_window != AmapWindowCheck::Unverified || self.service ||
            !map.active || !map.ready || map.card == 0 || map.permission_revision == 0 ||
            map.recovery != MapRecovery::None { return None; }
        Some(self.since? + CARWITH_REBIND_WINDOW + VERIFIER_POLL)
    }

    fn begin_final_check(&mut self, now: tokio::time::Instant, map: MapStatus) -> bool {
        let Some(end) = self.final_poll_end(map) else { return false; };
        if now < end - VERIFIER_POLL || now >= end { return false; }
        self.amap_window = AmapWindowCheck::FinalAttempt;
        true
    }

    fn must_retire(&mut self, now: tokio::time::Instant, map: MapStatus) -> bool {
        self.expired(now, map) && self.final_poll_end(map).is_none_or(|end| now >= end)
    }

    fn expired(&mut self, observed_at: tokio::time::Instant, map: MapStatus) -> bool {
        let elapsed = observed_at.duration_since(*self.since.get_or_insert(observed_at));
        self.service |= matches!(map.recovery, MapRecovery::Permission | MapRecovery::Binding);
        self.carwith |= map.recovery == MapRecovery::CarWithDisplay;
        if !self.service {
            return elapsed >= if self.carwith { CARWITH_REBIND_WINDOW } else { MAP_REBIND_WINDOW };
        }
        if elapsed < MAP_SERVICE_RECOVERY { return false; }
        // Even a revoke and regrant between two polls must end the old grace period.
        if map.recovery == MapRecovery::Permission || map.permission_revision == 0 ||
            elapsed >= MAP_SERVICE_RECOVERY + MAP_REBIND_WINDOW { return true; }
        *self.grace_grant.get_or_insert(map.permission_revision) != map.permission_revision
    }
}

trait MapSource: Send + Sync + 'static {
    fn sample(&self, request: Sample) -> Option<Vec<u8>>;
    fn set_presentation(&self, _presentation: Presentation) -> bool { true }
    fn has_image(_display: &Display, _card: u64) -> bool { true }
    fn projected_route() -> Option<Option<u64>> { None }
    fn with_projected_route_write(route: Option<u64>, write: &mut dyn FnMut() -> io::Result<usize>)
        -> Option<io::Result<usize>> {
        (Self::projected_route() == Some(route)).then(write)
    }
    fn sampled_guidance(&self) -> Option<u64> { None }
    fn is_current(&self) -> bool { true }
    fn verification_gate(&self) -> Option<&Arc<tokio::sync::Semaphore>> { None }
    fn verify_write(&self) -> bool { true }
    fn content_window_required(&self) -> bool { false }
    fn carwith_amap(&self) -> bool { false }
    fn supports_card_rebind(&self) -> bool { false }
    fn rebind_card(&self, _card: u64) -> bool { false }
    fn with_current_card<T>(&self, action: impl FnOnce() -> T) -> Option<T> {
        self.is_current().then(action)
    }
    fn with_frame_write(&self, round: u64, guidance: u64, require_ready: bool, map_status: fn() -> MapStatus,
        write: &mut dyn FnMut() -> io::Result<usize>) -> Option<io::Result<usize>> {
        let status = map_status();
        (status.round == round && status.guidance == guidance &&
            (status.ready_round() == Some(round)) == require_ready).then(write)
    }
}
impl Drop for Encoder {
    fn drop(&mut self) { crate::with_env(|env| env.call_method(self.0.as_obj(),"close","()V",&[]).map(|_|())); }
}
impl Encoder {
    fn map_status() -> MapStatus {
        let Some(bridge) = crate::TRANSCODER_BRIDGE.read().clone() else { return MapStatus::default(); };
        let [packed, card, guidance, scene, recovery, permission_revision, content_window] = crate::with_env(|env| env.with_local_frame(4, |env| {
            let observation = env.call_method(bridge.as_obj(), "clusterMapObservation", "()[J", &[])?.l()?;
            let mut fields = [0_i64; 7];
            env.get_long_array_region(&JLongArray::from(observation), 0, &mut fields)?;
            Ok(fields.map(|value| value as u64))
        })).unwrap_or_default();
        MapStatus { round: packed >> 2, active: packed & 2 != 0, ready: packed & 1 != 0, card, guidance, scene, permission_revision,
            content_window: content_window == 1,
            recovery: match recovery {
                0 => MapRecovery::None,
                2 => MapRecovery::Binding,
                3 => MapRecovery::CarWithDisplay,
                _ => MapRecovery::Permission,
            } }
    }

    fn open(d: &Display, round: u64, card: u64) -> Option<Self> {
        let bridge = crate::TRANSCODER_BRIDGE.read().clone()?;
        let [x,y,w,h] = d.safe;
        crate::with_env(|env| env.with_local_frame(4,|env| {
            let object = env.call_method(bridge.as_obj(),"openClusterMap","(IIIIIIIJJ)Lio/github/hypercar/core/ClusterMapEncoder;",
                &[d.width.into(),d.height.into(),x.into(),y.into(),w.into(),h.into(),d.encoder_fps.into(),
                    (round as i64).into(), (card as i64).into()])?.l()?;
            if object.is_null() { return Ok(None); }
            let verify = env.call_method(&object, "needsCardVerification", "()Z", &[])?.z()?;
            Ok(Some(Self(env.new_global_ref(object)?, verify.then(|| Arc::new(tokio::sync::Semaphore::new(1))))))
        })).flatten()
    }
}
impl MapSource for Encoder {
    fn verification_gate(&self) -> Option<&Arc<tokio::sync::Semaphore>> { self.1.as_ref() }
    fn verify_write(&self) -> bool {
        crate::with_env(|env| env.call_method(self.0.as_obj(), "verifyCardWrite", "()Z", &[])?.z()) == Some(true)
    }
    fn content_window_required(&self) -> bool {
        crate::with_env(|env| env.call_method(self.0.as_obj(), "contentWindowRequired", "()Z", &[])?.z()) == Some(true)
    }
    fn carwith_amap(&self) -> bool {
        crate::with_env(|env| env.call_method(self.0.as_obj(), "isCarWithAmap", "()Z", &[])?.z()) == Some(true)
    }
    fn set_presentation(&self, presentation: Presentation) -> bool {
        let [x, y, w, h] = presentation.safe;
        let [bx, by, bw, bh] = presentation.background;
        let mode = |night: Option<bool>| night.map_or(-1, i32::from);
        crate::with_env(|env| env.call_method(self.0.as_obj(), "setPresentation", "(IIIIIIIIII)V",
            &[x.into(), y.into(), w.into(), h.into(), mode(presentation.ui_night.or(presentation.legacy_night)).into(),
              mode(presentation.map_night.or(presentation.legacy_night)).into(),
              bx.into(), by.into(), bw.into(), bh.into()]).map(|_| ())).is_some()
    }
    fn projected_route() -> Option<Option<u64>> { crate::speech_resource::projected_route_generation() }
    fn with_projected_route_write(route: Option<u64>, write: &mut dyn FnMut() -> io::Result<usize>)
        -> Option<io::Result<usize>> {
        crate::speech_resource::with_projected_route_write(route, write)
    }

    fn has_image(display: &Display, card: u64) -> bool {
        let Some(bridge) = crate::TRANSCODER_BRIDGE.read().clone() else { return false; };
        let [_, _, w, h] = display.safe;
        crate::with_env(|env| env.call_method(bridge.as_obj(), "clusterMapHasImage", "(JII)Z",
            &[(card as i64).into(), w.into(), h.into()])?.z()) == Some(true)
    }

    fn sample(&self, request: Sample) -> Option<Vec<u8>> {
        crate::with_env(|env| env.with_local_frame(4,|env| {
            let bytes = match request {
                Sample::First(options) => env.call_method(self.0.as_obj(),"firstSample","(I)[B",&[i32::from(options).into()])?,
                Sample::Next(sync, options) => env.call_method(self.0.as_obj(),"nextSample","(ZI)[B",
                    &[sync.into(), i32::from(options).into()])?,
                Sample::Clear(require_ready) => env.call_method(self.0.as_obj(),"clearSample","(Z)[B",
                    &[require_ready.into()])?,
            }.l()?;
            if bytes.is_null() { return Ok(None); }
            let array = JByteArray::from(bytes);
            if !(1..=4*1024*1024).contains(&env.get_array_length(&array)?) { return Ok(None); }
            Ok(Some(env.convert_byte_array(array)?))
        })).flatten()
    }

    fn sampled_guidance(&self) -> Option<u64> {
        Some(crate::with_env(|env| env.call_method(self.0.as_obj(), "lastSampleGuidance", "()J", &[])?.j())
            .unwrap_or(0) as u64)
    }

    fn is_current(&self) -> bool {
        crate::with_env(|env| env.call_method(self.0.as_obj(), "isCardCurrent", "()Z", &[])?.z()) == Some(true)
    }

    fn supports_card_rebind(&self) -> bool { true }

    fn rebind_card(&self, card: u64) -> bool {
        crate::with_env(|env| env.call_method(self.0.as_obj(), "rebindCard", "(J)Z", &[(card as i64).into()])?.z()) == Some(true)
    }

    fn with_current_card<T>(&self, action: impl FnOnce() -> T) -> Option<T> {
        struct Permit<'a> { encoder: &'a GlobalRef, stamp: i64 }
        impl Drop for Permit<'_> {
            fn drop(&mut self) {
                crate::with_env(|env| env.call_method(self.encoder.as_obj(), "releaseCardWrite", "(J)V",
                    &[self.stamp.into()])?.v());
            }
        }
        let stamp = crate::with_env(|env| env.call_method(self.0.as_obj(), "acquireCardWrite", "()J", &[])?.j())?;
        if stamp == 0 { return None; }
        let _permit = Permit { encoder: &self.0, stamp };
        Some(action())
    }

    fn with_frame_write(&self, round: u64, guidance: u64, require_ready: bool, _map_status: fn() -> MapStatus,
        write: &mut dyn FnMut() -> io::Result<usize>) -> Option<io::Result<usize>> {
        crate::with_navigation_source_write(|bridge| crate::with_env(|env| {
            env.call_method(bridge.as_obj(), "acquireClusterMapWrite", "(JZJ)J",
                &[(round as i64).into(), require_ready.into(), (guidance as i64).into()])?.j()
        }), || self.with_current_card(write)).flatten()
    }
}

#[derive(Default, Clone)]
struct Request {
    display_index: Option<usize>,
    suggestion_index: Option<usize>,
    // A truncated early queue disables only unsolicited SETUP. Explicit
    // selections still require HCP3 allocation and retirement checks.
    hcp3_receiver: bool,
    probe_suppressed: bool,
    grant: Option<Arc<AtomicBool>>,
    grant_since: Option<Instant>,
    first_idr_written: Arc<AtomicBool>,
    #[cfg(test)]
    probe_written_at: Arc<std::sync::OnceLock<Instant>>,
    first_idr_recovery_request: Option<Instant>,
    late_map_request: Option<Instant>,
    stream_retry_request: Option<Instant>,
    map_options: Option<u8>,
    presentations: Vec<(String, Presentation)>,
    options_revision: u64,
    keyframe: u64,
    keyframe_baseline: u64,
    selection: u64,
    show_revision: u64,
    revoked_show_revision: u64,
    returning_after_stop: bool,
    id85_replay_receiver: bool,
    last_selection: Option<Selection>,
}

impl Request {
    fn allows_hcp3_probe(&self) -> bool { self.hcp3_receiver && !self.probe_suppressed }

    fn presentation(&self, display: &Display) -> Presentation {
        self.presentations.iter().find(|(id, _)| same_uuid(id, &display.uuid))
            .map_or_else(|| Presentation::from_display(display), |(_, p)| *p)
    }
    fn has_live_grant(&self) -> bool {
        self.grant.as_ref().is_some_and(|grant| grant.load(Ordering::Acquire))
    }

    fn first_idr_deadline(&self, display: &Display) -> Option<Instant> {
        if !same_uuid(&display.uuid, BMW_IC_UUID) || self.first_idr_written.load(Ordering::Acquire) {
            return None;
        }
        self.grant_since.map(|at| at + BMW_FIRST_IDR_WINDOW)
    }

    fn id85_first_delivery(&self, display: &Display, session: &ScreenSession) -> bool {
        let params = &session.params;
        // The motorcycle profile shares ID8.5's wire name, and desktop receivers
        // may use the BMW display UUID. Neither uses the MGU decoder.
        self.has_live_grant() && self.first_idr_deadline(display).is_some() &&
            params.head_unit_profile == "bmw_id85" && !params.skip_bluetooth_handoff &&
            !params.desktop_receiver && !session.software_receiver
    }

    fn delay_map_return(&self, display: &Display, session: &ScreenSession) -> bool {
        self.returning_after_stop && self.id85_first_delivery(display, session)
    }

    fn request_first_idr_recovery(&mut self, received_at: Instant) -> bool {
        if !self.has_live_grant() ||
            self.first_idr_written.load(Ordering::Acquire) ||
            self.grant_since.is_none_or(|at| received_at < at + BMW_FIRST_IDR_WINDOW) {
            return false;
        }
        // An early duplicate while the map is missing must not burn the
        // receiver's one explicit retry after automatic discovery expires.
        let late = self.grant_since.is_some_and(|at| received_at >= at + MAP_SERVICE_RECOVERY)
            && self.late_map_request.is_none();
        if late { self.late_map_request = Some(received_at); }
        if self.first_idr_recovery_request.is_some() { return late; }
        self.first_idr_recovery_request = Some(received_at);
        true
    }

    fn request_stream_retry(&mut self, received_at: Instant) -> bool {
        if self.stream_retry_request.is_some_and(|previous| received_at <= previous) { return false; }
        self.stream_retry_request = Some(received_at);
        true
    }
}

fn id85_return_hold(setup_at: Instant, deadline: Option<Instant>) -> Duration {
    deadline.map_or(ID85_MAP_RETURN_DELAY, |end| {
        end.saturating_duration_since(setup_at)
            .saturating_sub(ID85_LIVE_IDR_BUDGET).min(ID85_MAP_RETURN_DELAY)
    })
}

fn id85_return_schedule(setup_at: Instant, deadline: Option<Instant>) -> (Instant, Instant) {
    let hold = id85_return_hold(setup_at, deadline);
    let send_at = setup_at + hold;
    (send_at - hold.min(ID85_RETURN_CAPTURE_LEAD), send_at)
}

// ID7 through ID8.5 share a profile. Limit the additional configuration to
// the known ID8.5 MGU models in this session's authenticated /info. Never
// infer it from a remembered Bluetooth name, the IC UUID or the profile alone.
fn id85_replay_receiver(info: &Value) -> bool {
    let Some(fields) = info.as_dict() else { return false; };
    for key in ["manufacturer", "name"] {
        if fields.iter().filter(|(k, _)| k.as_str() == Some(key)).count() > 1 { return false; }
    }
    airplay::mgu_model_compatible(info) &&
        info.get("manufacturer").is_none_or(|v| v.as_str() == Some("BMW")) &&
        matches!(info.get("model").and_then(Value::as_str),
            Some("MGU-86" | "MGU-55" | "MGU-86-BMW" | "MGU-55-BMW"))
}

// Lives inside a single selected type111 writer. Repeated showUI, scene
// updates and forceKeyFrame cannot move the deadline or create another one.
enum Id85ReturnReplay {
    Off,
    AwaitingFirst,
    Waiting(Instant),
}

impl Id85ReturnReplay {
    fn first_written(&mut self, at: Instant) {
        if matches!(self, Self::AwaitingFirst) { *self = Self::Waiting(at); }
    }

    fn due(&self, at: Instant) -> bool {
        matches!(self, Self::Waiting(first) if at >= *first + ID85_RETURN_REPLAY_DELAY)
    }

    // A selection or viewport change may deny the picture prefix after
    // VideoConfig drained. Leave the sender waiting for a fresh IDR then,
    // but never send the extra configuration a second time.
    fn config_written(&mut self, started: Instant, at: Option<Instant>) -> Option<Duration> {
        let at = at.filter(|config| *config >= started)?;
        let Self::Waiting(first) = *self else { return None; };
        if !self.due(at) { return None; }
        *self = Self::Off;
        Some(at - first)
    }
}

// Only a validated, on-time return allocation gets a delivery budget. Anchor
// its absolute cap to the original grant, never to retries or later showUI.
fn id85_delivery_deadline(original: Option<Instant>, setup_at: Instant, ready_at: Instant) -> Option<Instant> {
    original.map(|end| {
        if setup_at >= end { return end; }
        end.max(ready_at.min(end) + ID85_LIVE_IDR_BUDGET)
    })
}

fn before_first_idr_deadline(deadline: Option<Instant>) -> bool {
    deadline.is_none_or(|at| Instant::now() < at)
}

// An early showUI may be the only request the receiver sends. Remember a
// missing projected window, never a socket or an encoder. A transient mini-map
// can disappear during preflight. Only an allocation spends the late retry.
#[derive(Default)]
struct LateMapWindow {
    waiting: Option<(u64, u64)>,
    consumed: Option<u64>,
    window: Option<(u64, u64, u64, Instant)>,
    // One confirmed rejection retry per selection, not per sampled card.
    rejected: Option<(u64, tokio::time::Instant)>,
    exhausted_show: Option<u64>,
}

impl LateMapWindow {
    fn retry_rejected(&mut self, request: &Request, round: u64) -> bool {
        let show = request.show_revision;
        if !request.has_live_grant() || request.first_idr_written.load(Ordering::Acquire) ||
            self.consumed == Some(show) {
            return false;
        }
        if self.rejected.is_some_and(|(id, _)| id == show) {
            // A different card token is not a new receiver selection.
            self.exhausted_show = Some(show);
            return false;
        }
        self.waiting = Some((show, round));
        self.rejected = Some((show, tokio::time::Instant::now() + Duration::from_millis(500)));
        true
    }

    fn owns_recovery(&self, request: &Request, map: MapStatus) -> bool {
        map.content_window && self.waiting == Some((request.show_revision, map.round))
    }

    fn observe(&mut self, request: &Request, map: Option<MapStatus>) {
        if !request.has_live_grant() || request.first_idr_written.load(Ordering::Acquire) {
            self.waiting = None;
            self.window = None;
        } else if let Some(m) = map.filter(|m| m.active && !m.ready && m.recovery == MapRecovery::CarWithDisplay) {
            self.waiting = Some((request.show_revision, m.round));
        }
    }

    fn deadline(&self, request: &Request, map: MapStatus, main: u64, now: Instant) -> Option<Instant> {
        let start = request.grant_since?;
        if !request.has_live_grant() || request.first_idr_written.load(Ordering::Acquire) ||
            self.exhausted_show == Some(request.show_revision) ||
            !self.owns_recovery(request, map) || map.card == 0 || map.ready_round().is_none() ||
            now < start + BMW_FIRST_IDR_WINDOW { return None; }
        if self.consumed == Some(request.show_revision) {
            return self.window.and_then(|(show, connection, round, end)|
                (show == request.show_revision && main == connection && map.round == round && now < end).then_some(end));
        }
        let end = if now > start + MAP_SERVICE_RECOVERY {
            let at = request.late_map_request?;
            if at < start + MAP_SERVICE_RECOVERY || at > now || now >= at + BMW_FIRST_IDR_RECOVERY_WAIT { return None; }
            (now + BMW_FIRST_IDR_WINDOW).min(at + BMW_FIRST_IDR_RECOVERY_WAIT)
        } else { now + BMW_FIRST_IDR_WINDOW };
        Some(end)
    }

    fn allocated(&mut self, show: u64, main: u64, round: u64, late_end: Option<Instant>) {
        self.consumed = Some(show);
        self.window = late_end.map(|end| (show, main, round, end));
    }
}

#[derive(Clone, Copy)]
struct Selection { received_at: Instant, map_options: Option<u8>, stop_ui: bool }

impl Selection {
    fn parse(command: &str, body: &Value, received_at: Instant) -> Option<(String, Self)> {
        let id = crate::receiver_ui::display_target(body).ok()??;
        let params = body.get("params");
        if params.is_some_and(|value| value.as_dict().is_none()) { return None; }
        let nested = params.and_then(|p| p.get("url"));
        let top = body.get("url");
        let map_options = match command {
            "stopUI" => None,
            "showUI" => {
                match (nested, top) {
                    (Some(a), Some(b)) if a != b => {
                        let (a, b) = (a.as_str()?, b.as_str()?);
                        let options = map_url_options(a)?;
                        if a.split('?').next() != b.split('?').next() || map_url_options(b) != Some(options) { return None; }
                        Some(options)
                    }
                    _ => match nested.or(top) {
                        Some(url) => map_url_options(url.as_str()?),
                        None => None,
                    },
                }
            }
            _ => return None,
        };
        Some((id, Self { received_at, map_options, stop_ui: command == "stopUI" }))
    }

    fn follows(self, previous: Self) -> bool {
        self.received_at > previous.received_at ||
            (self.received_at == previous.received_at && previous.map_options.is_some() && self.map_options.is_none())
    }

    fn apply(self, request: &mut Request) -> bool {
        if request.last_selection.is_some_and(|last| !self.follows(last)) { return false; }
        request.last_selection = Some(self);
        if self.map_options.is_some() {
            // The current IC owns the same stream while its display preferences change.
            if request.has_live_grant() {
                if request.map_options == self.map_options { return false; }
                request.map_options = self.map_options;
                request.options_revision = request.options_revision.wrapping_add(1);
                return true;
            }
            request.map_options = self.map_options;
            request.grant_since = Some(self.received_at);
            request.first_idr_written = Arc::new(AtomicBool::new(false));
            request.first_idr_recovery_request = None;
            request.late_map_request = None;
            request.stream_retry_request = None;
            request.keyframe_baseline = request.keyframe;
            request.show_revision = request.show_revision.wrapping_add(1);
            request.grant = Some(Arc::new(AtomicBool::new(true)));
        } else {
            request.map_options = None;
            request.grant_since = None;
            request.selection = request.selection.wrapping_add(1);
            if let Some(grant) = request.grant.take() {
                // Only an explicit stop of this map arms the next grant. Ignore
                // a startup stop, non-map showUI and stops for unrelated panels.
                request.returning_after_stop = self.stop_ui;
                request.revoked_show_revision = request.show_revision;
                grant.store(false, Ordering::Release);
            }
        }
        true
    }

    fn apply_to_display(self, index: usize, request: &mut Request) -> bool {
        if request.last_selection.is_some_and(|last| !self.follows(last)) { return false; }
        if request.display_index != Some(index) {
            if self.map_options.is_none() {
                // Multiple panels start without a selection. A stop for the
                // suggested panel still closes that route to a new suggestion.
                return request.display_index.is_none() && request.suggestion_index == Some(index) && self.apply(request);
            }
            // A different UUID always replaces the grant, even for the same URL.
            if let Some(grant) = request.grant.take() { grant.store(false, Ordering::Release); }
            request.returning_after_stop = false;
            request.display_index = Some(index);
        }
        self.apply(request)
    }
}

#[derive(Default)]
enum IngressState {
    // Before authenticated /info, remember ambiguity without discarding
    // commands for receivers that do not use ID9's dual-panel protocol.
    Waiting {
        entries: Vec<(String, Selection, bool)>,
        truncated: bool,
        // Only a confirmed ID9 IC can replay a selection lost to queue pressure.
        id9_latest: Option<Vec<(String, Selection)>>,
    },
    Active { uuids: Vec<String>, latest: Vec<Option<Selection>>, since: Instant, request: Arc<watch::Sender<Request>> },
    #[default]
    Disabled,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Presentation {
    safe: [i32; 4],
    background: [i32; 4],
    ui_night: Option<bool>,
    map_night: Option<bool>,
    legacy_night: Option<bool>,
}

impl Presentation {
    fn from_display(display: &Display) -> Self {
        let (ui_night, map_night) = display.initial_appearance;
        Self { safe: display.safe, background: display.background, ui_night, map_night, legacy_night: None }
    }
}

struct PanelView {
    uuid: String,
    areas: Vec<Option<ViewSafeArea>>,
    presentation: Presentation,
    appearance_order: crate::receiver_ui::AppearanceOrder,
    area_updated_at: Option<Instant>,
}

// Pending gestures keep neither the map grant nor the 111 task alive.
struct ZoomPermit {
    id: u64,
    grant: std::sync::Weak<AtomicBool>,
    request: std::sync::Weak<watch::Sender<Request>>,
}
static ZOOM: parking_lot::Mutex<Option<ZoomPermit>> = parking_lot::Mutex::new(None);

impl ZoomPermit {
    fn live(&self) -> bool {
        self.grant.upgrade().is_some_and(|g| g.load(Ordering::Acquire)) &&
            self.request.upgrade().is_some_and(|s| !s.is_closed())
    }
}

pub(crate) fn zoom_current(id: u64) -> bool {
    ZOOM.lock().as_ref().is_some_and(|p| p.id == id && p.live())
}

/// One mailbox for the control and event sockets of this session.
pub(crate) struct Ingress {
    zoom_attempt: AtomicU64,
    id9_dual_panel: std::sync::OnceLock<()>,
    hcp3_trace: std::sync::OnceLock<u64>,
    state: parking_lot::Mutex<IngressState>,
    trace_count: AtomicUsize,
    hcp3_other_trace_count: AtomicUsize,
    panels: parking_lot::Mutex<Vec<PanelView>>,
}

impl Default for Ingress {
    fn default() -> Self {
        Self { zoom_attempt: AtomicU64::new(0), state: parking_lot::Mutex::new(IngressState::Waiting {
                entries: Vec::new(), truncated: false, id9_latest: None,
            }),
            hcp3_trace: Default::default(), id9_dual_panel: Default::default(), trace_count: AtomicUsize::new(0),
            hcp3_other_trace_count: AtomicUsize::new(0), panels: Default::default() }
    }
}

impl Ingress {
    pub(crate) fn track_pending_id9_selections(&self) {
        if let IngressState::Waiting { id9_latest, .. } = &mut *self.state.lock() {
            id9_latest.get_or_insert_with(Vec::new);
        }
    }

    pub(crate) fn enable_hcp3_diagnostics(&self, trace: u64) {
        let _ = self.hcp3_trace.set(trace);
    }

    pub(crate) fn configure_views(&self, displays: &[Display]) {
        if displays.iter().any(|d| d.id9_dual_panel) { let _ = self.id9_dual_panel.set(()); }
        *self.panels.lock() = displays.iter().map(|d| PanelView { uuid: d.uuid.clone(),
            areas: d.view_areas.clone(), presentation: Presentation::from_display(d),
            appearance_order: Default::default(), area_updated_at: None }).collect();
    }

    // A viewport or appearance update changes drawing only. It never grants the map.
    fn change_view(&self, uuid: &str, change: impl FnOnce(&mut PanelView) -> bool) -> Option<bool> {
        let state = self.state.lock();
        if matches!(*state, IngressState::Disabled) { return None; }
        let mut views = self.panels.lock();
        let panel = views.iter_mut().find(|p| same_uuid(&p.uuid, uuid))?;
        let before = panel.presentation;
        if !change(panel) { return Some(false); }
        if panel.presentation != before {
            if let IngressState::Active { request, uuids, .. } = &*state {
                request.send_modify(|r| {
                    if let Some((_, value)) = r.presentations.iter_mut().find(|(id, _)| same_uuid(id, uuid)) {
                        *value = panel.presentation;
                    }
                    if r.display_index.and_then(|i| uuids.get(i)).is_some_and(|id| same_uuid(id, uuid)) {
                        r.options_revision = r.options_revision.wrapping_add(1);
                    }
                });
            }
        }
        Some(true)
    }

    fn zoom_grant(&self, target: &str, received_at: Instant) -> Option<ZoomPermit> {
        let state = self.state.lock();
        let IngressState::Active { uuids, since, request, .. } = &*state else { return None; };
        let current = request.borrow();
        if received_at < *since || request.is_closed() || !current.has_live_grant() ||
            current.grant_since.is_some_and(|start| received_at < start) ||
            !same_uuid(uuids.get(current.display_index?)?, target) { return None; }
        Some(ZoomPermit { id: 0, grant: Arc::downgrade(current.grant.as_ref()?), request: Arc::downgrade(request) })
    }

    pub(crate) fn zoom(&self, command: &Value, received_at: Instant) -> Result<(), (u16, &'static str)> {
        let attempt = self.zoom_attempt.load(Ordering::Acquire);
        if attempt == 0 { return Err((501, "Not Implemented")); }
        self.zoom_with(command, received_at, |direction, mut permit| {
            let token = {
                static NEXT: AtomicU64 = AtomicU64::new(1);
                let mut slot = ZOOM.lock();
                if !permit.live() { return false; }
                permit.id = slot.as_ref().filter(|old| old.grant.ptr_eq(&permit.grant))
                    .map_or_else(|| NEXT.fetch_add(1, Ordering::Relaxed), |old| old.id);
                let id = permit.id;
                *slot = Some(permit);
                id
            };
            let bridge = crate::TRANSCODER_BRIDGE.read().clone();
            bridge.and_then(|bridge| crate::with_env(|env|
                env.call_method(bridge.as_obj(), "mhi2qZoom", "(IJJ)Z", &[direction.into(), (attempt as i64).into(), (token as i64).into()])?.z())) == Some(true)
        })
    }

    fn zoom_with(&self, command: &Value, received_at: Instant, enqueue: impl FnOnce(i32, ZoomPermit) -> bool)
        -> Result<(), (u16, &'static str)> {
        let bad = (400, "Bad Request");
        let unsupported = (501, "Not Implemented");
        let target = crate::receiver_ui::display_target(command).map_err(|_| bad)?.ok_or(bad)?;
        let direction = command.get("params").and_then(|p| p.get("zoomDirection"))
            .and_then(Value::as_int).filter(|d| matches!(d, 0 | 1)).ok_or(bad)? as i32;
        let grant = self.zoom_grant(&target, received_at).ok_or(unsupported)?;
        // Never hold the session/selection locks across a callback into Android.
        if grant.live() && enqueue(direction, grant) { Ok(()) } else { Err(unsupported) }
    }

    pub(crate) fn update_area(&self, params: &Value, received_at: Instant) -> Option<bool> {
        let uuid = uuid_text(params.get("uuid"))?;
        self.change_view(&uuid, |view| {
            // Only a matched instrument belongs to this ingress. The main
            // display has its own CarKit identity and viewport validation.
            if self.id9_dual_panel.get().is_some() && !panel_aliases_match(params, &view.uuid) { return false; }
            let index = params.get("viewAreaIndex").and_then(Value::as_int).and_then(|n| usize::try_from(n).ok());
            let Some(safe) = index.and_then(|i| view.areas.get(i)).copied().flatten() else { return false; };
            if params.get("adjacentViewAreas").is_some_and(|v| v.as_array().is_none()) { return false; }
            // Both RTSP readers acknowledge valid commands. Only the most recent
            // layout for this panel changes its presentation.
            if !crate::receiver_ui::accept_timestamp(&mut view.area_updated_at, received_at) { return true; }
            view.presentation.safe = safe.safe;
            view.presentation.background = safe.background;
            true
        })
    }

    pub(crate) fn set_legacy_night(&self, dark: bool) {
        let ids: Vec<_> = self.panels.lock().iter().map(|p| p.uuid.clone()).collect();
        for id in ids {
            self.change_view(&id, |panel| { panel.presentation.legacy_night = Some(dark); true });
        }
    }

    pub(crate) fn appearance(&self, uuid: &str, map: bool, dark: bool, received_at: Instant) -> bool {
        self.change_view(uuid, |view| {
            if !view.appearance_order.accept(map, received_at) { return false; }
            if map { view.presentation.map_night = Some(dark); } else { view.presentation.ui_night = Some(dark); }
            true
        }) == Some(true)
    }
    fn trace_selection(&self, command: &str, body: &Value, reason: &str) {
        let target = crate::receiver_ui::display_target(body).ok().flatten();
        let url = body.get("params").and_then(|params| params.get("url")).or_else(|| body.get("url"));
        let path = url.and_then(Value::as_str).map(|value| value.split('?').next().unwrap_or(value));
        let instrument_target = target.as_ref().and_then(|id| {
            if same_uuid(id, BMW_IC_UUID) || same_uuid(id, BMW_STAGE_UUID) { return Some(true); }
            match &*self.state.lock() {
                IngressState::Active { uuids, .. } => Some(uuids.iter().any(|uuid| same_uuid(uuid, id))),
                _ => None,
            }
        });
        let hcp3 = self.hcp3_trace.get();
        let map_path = matches!(path, Some(MAP_URL | INSTRUMENT_ROOT));
        if hcp3.is_none() && instrument_target != Some(true) && !map_path { return; }
        // Before /info only the URL may identify an instrument request. Once
        // attached, a command to the main UUID must not spend the panel budget.
        if hcp3.is_some() && !instrument_target.unwrap_or(map_path) {
            if self.hcp3_other_trace_count.fetch_add(1, Ordering::Relaxed) >= 4 { return; }
        } else if self.trace_count.fetch_add(1, Ordering::Relaxed) >= 12 { return; }
        let uuid = target.filter(|id| crate::receiver_ui::validate_screen_uuid(id).is_ok());
        let kind = match url.and_then(Value::as_str) {
            Some(value) if map_url_options(value).is_some() =>
                if path == Some(INSTRUMENT_ROOT) { "instrument_root" } else { "instrument_map" },
            _ if url.is_none() => "absent",
            _ => "unsupported",
        };
        if let Some(trace) = hcp3 {
            let target = if uuid.is_some() { "present" } else { "invalid_or_missing" };
            crate::emit_log(&format!("HCP3-CLUSTER: RTSP#{trace} command={command} target={target} url_type={kind} result={reason}"));
        } else {
            crate::emit_log(&format!("CLUSTER: command={command} uuid={} url_type={kind} result={reason}",
                uuid.as_deref().unwrap_or("invalid_or_missing")));
        }
    }

    pub(crate) fn queue(&self, command: &str, body: &Value, received_at: Instant, first_request: impl FnOnce() -> bool) {
        if !matches!(command, "showUI" | "stopUI") { return; }
        let Some((id, selection)) = Selection::parse(command, body, received_at) else {
            self.trace_selection(command, body, "invalid_target_or_url");
            return;
        };
        if same_uuid(&id, BMW_STAGE_UUID) {
            self.trace_selection(command, body, "stage_target");
            return;
        }
        let mut stop_timing = None;
        let result = match &mut *self.state.lock() {
            IngressState::Waiting { entries, truncated, id9_latest } => {
                let consistent = command_aliases_match(body, &id);
                if self.id9_dual_panel.get().is_some() && !consistent { return; }
                if !first_request() { return; }
                // Preserve a short command history so a show on B followed by a stop
                // on B cannot resurrect the previously selected display A after SETUP.
                const MAX_PENDING_SELECTIONS: usize = 32;
                if let (true, Some(latest)) = (consistent, id9_latest) {
                    // Both readers can enqueue out of order. A late show for
                    // this UUID must not displace a newer stop.
                    if let Some((_, last)) = latest.iter_mut().find(|(key, _)| same_uuid(key, &id)) {
                        if selection.follows(*last) { *last = selection; }
                    } else {
                        if latest.len() == MAX_PENDING_SELECTIONS { latest.remove(0); }
                        latest.push((id.clone(), selection));
                    }
                }
                if entries.len() == MAX_PENDING_SELECTIONS {
                    *truncated = true;
                    if let Some(index) = entries.iter().position(|(uuid, _, _)| !same_uuid(uuid, BMW_IC_UUID)) {
                        entries.remove(index);
                    } else if same_uuid(&id, BMW_IC_UUID) {
                        entries.remove(0);
                    } else {
                        return;
                    }
                }
                entries.push((id, selection, consistent));
                "awaiting_authenticated_displays"
            }
            IngressState::Active { uuids, latest, since, request } if received_at >= *since => {
                if self.id9_dual_panel.get().is_some() && !command_aliases_match(body, &id) { return; }
                if let Some(index) = uuids.iter().position(|uuid| same_uuid(uuid, &id)) {
                    if first_request() && latest[index].is_none_or(|previous| selection.follows(previous)) {
                        latest[index] = Some(selection);
                        if request.send_if_modified(|desired| {
                            let same_grant = desired.display_index == Some(index) && desired.has_live_grant();
                            let started = desired.grant_since;
                            let changed = selection.apply_to_display(index, desired);
                            if changed && same_grant && selection.stop_ui && same_uuid(&id, BMW_IC_UUID) {
                                stop_timing = started.map(|show| (desired.show_revision,
                                    received_at.saturating_duration_since(show), desired.first_idr_written.load(Ordering::Acquire)));
                            }
                            let recover = same_grant && selection.map_options.is_some() &&
                                if same_uuid(&id, BMW_IC_UUID) { desired.request_first_idr_recovery(received_at) }
                                else { desired.request_stream_retry(received_at) };
                            changed || recover
                        }) {
                            "selection_updated"
                        } else { "unchanged_or_stale" }
                    } else { "replayed_or_stale" }
                } else { "unconfirmed_uuid" }
            }
            IngressState::Active { .. } => "prior_session_command",
            _ => "instrument_unavailable",
        };
        self.trace_selection(command, body, result);
        if let Some((revision, elapsed, idr)) = stop_timing {
            crate::emit_log(&format!("CLUSTER: BMW stopUI revision={revision} show_to_stop_ms={} first_idr_written={idr} receiver_display=unknown",
                elapsed.as_millis()));
        }
    }

    #[cfg(test)]
    fn attach(&self, uuid: String, since: Instant, mut initial: Request) -> watch::Receiver<Request> {
        initial.display_index = Some(0);
        self.attach_displays(vec![uuid], since, initial)
    }

    fn attach_displays(&self, uuids: Vec<String>, since: Instant, mut initial: Request) -> watch::Receiver<Request> {
        let mut state = self.state.lock();
        initial.presentations = self.panels.lock().iter().map(|p| (p.uuid.clone(), p.presentation)).collect();
        let mut latest = vec![None; uuids.len()];
        if let IngressState::Waiting { entries, truncated, id9_latest } = &mut *state {
            // The evicted command could have been a stop for this dynamic UUID.
            if *truncated { initial.probe_suppressed = true; }
            if self.id9_dual_panel.get().is_some() && uuids.len() == 1 {
                if let Some((id, selection)) = id9_latest.take().into_iter().flatten().find(|(id, _)| same_uuid(id, &uuids[0])) {
                    // Selection::follows coalesces this with any surviving copy.
                    entries.push((id, selection, true));
                }
            }
            entries.sort_by_key(|(_, selected, _)| selected.received_at);
            for (id, selection, consistent) in entries.iter().filter(|(_, selected, _)| selected.received_at >= since) {
                if self.id9_dual_panel.get().is_some() && !*consistent { continue; }
                if let Some(index) = uuids.iter().position(|uuid| same_uuid(uuid, id)) {
                    let selection = *selection;
                    if latest[index].is_none_or(|previous| selection.follows(previous)) {
                        latest[index] = Some(selection);
                        selection.apply_to_display(index, &mut initial);
                    }
                }
            }
        }
        let (request, receiver) = watch::channel(initial);
        *state = IngressState::Active { uuids, latest, since, request: Arc::new(request) };
        receiver
    }

    fn keyframe(&self, id: &str, received_at: Instant) {
        if let IngressState::Active { uuids, since, request, .. } = &*self.state.lock() {
            if received_at < *since { return; }
            request.send_if_modified(|desired| {
                if !desired.has_live_grant() || desired.grant_since.is_some_and(|since| received_at < since) ||
                    desired.display_index.and_then(|index| uuids.get(index)).is_none_or(|uuid| !same_uuid(uuid, id)) {
                    return false;
                }
                if same_uuid(id, BMW_IC_UUID) { desired.request_first_idr_recovery(received_at); }
                else { desired.request_stream_retry(received_at); }
                desired.keyframe = desired.keyframe.wrapping_add(1);
                true
            });
        }
    }

    fn disable(&self) {
        if let IngressState::Active { request, .. } = std::mem::take(&mut *self.state.lock()) {
            request.send_modify(|desired| {
                desired.selection = desired.selection.wrapping_add(1);
                if let Some(grant) = desired.grant.take() { grant.store(false, Ordering::Release); }
            });
        }
    }
}

#[derive(Default)]
pub(crate) struct Commands { ids: Vec<String>, ingress: Option<Arc<Ingress>> }

impl Drop for Commands {
    fn drop(&mut self) {
        if let Some(ingress) = &self.ingress { ingress.disable(); }
    }
}
impl Commands {
    pub(crate) fn new(info: &Value, reply: &Value, session: Arc<ScreenSession>, since: Instant, map_context: bool,
        tasks: &mut Vec<tokio::task::JoinHandle<()>>) -> Self {
        Self::with_source_since(info, reply, session, since, tasks, Display::source_available, Encoder::open, Encoder::map_status,
            map_context.then_some(foreground_map_entry))
    }

    #[cfg(test)]
    fn with_source<S: MapSource>(info: &Value, reply: &Value, session: Arc<ScreenSession>,
        tasks: &mut Vec<tokio::task::JoinHandle<()>>, available: fn(&Display) -> bool,
        open_source: fn(&Display, u64, u64) -> Option<S>, map_status: fn() -> MapStatus,
    ) -> Self {
        Self::with_source_since(info, reply, session, Instant::now(), tasks, available, open_source, map_status, None)
    }

    fn with_source_since<S: MapSource>(info: &Value, reply: &Value, session: Arc<ScreenSession>, since: Instant,
        tasks: &mut Vec<tokio::task::JoinHandle<()>>, available: fn(&Display) -> bool,
        open_source: fn(&Display, u64, u64) -> Option<S>, map_status: fn() -> MapStatus, foreground: Option<fn() -> i64>,
    ) -> Self {
        let auxiliary = info.get("displays").and_then(Value::as_array).into_iter().flatten()
            .filter(|d| display_kind(d) == Some(111));
        let ids: Vec<_> = auxiliary.clone().filter_map(display_uuid)
            .filter(|id| !same_uuid(id, &session.uuid)).collect();
        let enabled = alt_screen_enabled(reply);
        let mut matched_displays = 0;
        let confirmed_displays = session.control.cluster_display.get().map_or(0, Vec::len);
        let self_drawn = session.params.carwith_media_rate.is_none();
        let mhi2q = if self_drawn && enabled && session.params.head_unit_profile == "generic" && confirmed_displays > 0 {
            mhi2q_fps()
        } else { 0 };
        let displays: Vec<_> = session.control.cluster_display.get().into_iter().flatten().filter(|d| {
            if !enabled || !ids.iter().any(|id| same_uuid(id, &d.uuid)) { return false; }
            matched_displays += 1;
            available(d)
        }).cloned().map(|mut d| {
            // Self-drawn UI uses GPU zero-copy from the map SurfaceTexture.
            // Never exceed the receiver's declared /info maxFPS; keep the conservative default when undeclared.
            if self_drawn {
                if let Some(peer_max) = d.declared_max_fps {
                    let selected = mhi2q;
                    d.encoder_fps = self_map_rate(&d.uuid, d.bmw_instrument, peer_max, selected);
                    if selected > 0 {
                        crate::emit_log(&format!("MHI2Q: cluster requested={selected} peer={peer_max} fps={}", d.encoder_fps));
                    }
                }
            }
            d
        }).collect();
        let initial_display = (ids.len() == 1 && displays.len() == 1).then(|| &displays[0]);
        let initial_map = initial_display.and_then(|d| d.initial_map);
        let suggestion_url = displays.iter().any(|display| !display.suggest_urls.is_empty());
        crate::emit_log(&format!("CLUSTER: /info type111_ids={} peer_enabled={} request_listener={} initial_map={} suggestion_url={suggestion_url} confirmed_displays={confirmed_displays} matched_displays={matched_displays} source_ready_displays={}",
            ids.len(),enabled,!displays.is_empty(),initial_map.is_some(),displays.len()));
        // The authenticated BMW IC remains unambiguous alongside the separately advertised Stage.
        let single_bmw_ic = matches!(displays.as_slice(), [display] if display.bmw_instrument);
        enum ProbeRoute { Wait, AfterSuggestion, Hcp3 }
        let (probe_reason, route) = if !enabled {
            ("alt_screen_not_enabled", ProbeRoute::Wait)
        } else if displays.is_empty() {
            ("instrument_display_unavailable", ProbeRoute::Wait)
        } else if confirmed_displays != 1 || (!single_bmw_ic && auxiliary.count() != 1) {
            ("ambiguous_instrument_display", ProbeRoute::Wait)
        } else if initial_map.is_some() {
            ("initial_map_selected", ProbeRoute::Wait)
        } else if displays[0].initial_other_content {
            ("initial_non_map_or_ambiguous", ProbeRoute::Wait)
        } else if suggestion_url {
            ("eligible", ProbeRoute::AfterSuggestion)
        } else if session.params.head_unit_profile == "audi_hcp3" &&
            !session.params.desktop_receiver && !session.software_receiver && session.shared.is_some() &&
            initial_display.is_some_and(|d| hcp3_empty_map_offer(info, &session.uuid, &d.uuid)) {
            ("hcp3_empty_suggestions", ProbeRoute::Hcp3)
        } else {
            ("no_suggestion_url", ProbeRoute::Wait)
        };
        crate::emit_log(&format!("CLUSTER-PROBE: RTSP#{} eligibility={probe_reason}", session.control.trace_id()));
        let ingress = session.control.cluster_ingress();
        if !displays.is_empty() {
            if mhi2q > 0 {
                let attempt = crate::TRANSCODER_BRIDGE.read().clone().and_then(|bridge| crate::with_env(|env|
                    env.call_method(bridge.as_obj(), "mhi2qZoomAttempt", "()J", &[])?.j())).unwrap_or(0);
                ingress.zoom_attempt.store(attempt as u64, Ordering::Release);
            }
            // A BMW IC can stop before its first showUI, even when /info also lists Stage.
            let rx = ingress.attach_displays(displays.iter().map(|d| d.uuid.clone()).collect(), since, Request {
                display_index: (initial_display.is_some() || single_bmw_ic).then_some(0),
                suggestion_index: displays.iter().position(|display| !display.suggest_urls.is_empty()),
                hcp3_receiver: matches!(route, ProbeRoute::Hcp3),
                grant: initial_map.map(|_| Arc::new(AtomicBool::new(true))),
                grant_since: initial_map.map(|_| since),
                map_options: initial_map,
                id85_replay_receiver: single_bmw_ic && id85_replay_receiver(info),
                ..Default::default()
            });
            if let Some(trace) = ingress.hcp3_trace.get() {
                // Include valid early selections replayed by attach_displays. Drop
                // the watch borrow before logging so the readers can still write.
                let (selection, truncated) = {
                    let initial = rx.borrow();
                    (hcp3_selection(&initial), initial.hcp3_receiver && initial.probe_suppressed)
                };
                let probe_reason = if truncated { "early_selection_history_truncated" } else { probe_reason };
                crate::emit_log(&format!("HCP3-CLUSTER: RTSP#{trace} listener=true selection={selection} probe={probe_reason}"));
            }
            let map_context = foreground.filter(|_| matches!(displays.as_slice(), [display] if display.bmw_instrument))
                .map(|foreground| {
                    let (ack, received) = watch::channel(None);
                    tasks.push(crate::callback_context::spawn(report_foreground_map::<S>(session.clone(), rx.clone(),
                        foreground, Duration::from_millis(300), Some(ack))));
                    ForegroundMapContext { foreground, received }
                });
            tasks.push(crate::callback_context::spawn(run(displays, session, rx, open_source, map_status,
                map_context, matches!(route, ProbeRoute::AfterSuggestion))));
            Self { ids, ingress: Some(ingress) }
        } else {
            if let Some(trace) = ingress.hcp3_trace.get() {
                crate::emit_log(&format!("HCP3-CLUSTER: RTSP#{trace} listener=false probe={probe_reason} matched={matched_displays}"));
            }
            ingress.disable();
            Self { ids, ingress: None }
        }
    }
    #[cfg(test)]
    fn handle(&self, command: &str, body: &Value) -> bool {
        self.handle_test_at(command, body, Instant::now())
    }

    #[cfg(test)]
    fn handle_test_at(&self, command: &str, body: &Value, received_at: Instant) -> bool {
        if let Some(ingress) = &self.ingress { ingress.queue(command, body, received_at, || true); }
        self.dispatch(command, body, received_at)
    }

    pub(crate) fn dispatch(&self, command: &str, body: &Value, received_at: Instant) -> bool {
        if !matches!(command,"showUI"|"stopUI"|"forceKeyFrame") { return false; }
        let Ok(Some(id)) = crate::receiver_ui::display_target(body) else { return false; };
        if !self.ids.iter().any(|s| same_uuid(s,&id)) { return false; }
        if command == "forceKeyFrame" {
            if let Some(ingress) = &self.ingress {
                if ingress.id9_dual_panel.get().is_none() || command_aliases_match(body, &id) {
                    ingress.keyframe(&id, received_at);
                }
            }
        }
        true
    }
}

fn hcp3_selection(request: &Request) -> &'static str {
    if request.has_live_grant() {
        if request.last_selection.is_some() { "showUI_map" } else { "initial_map" }
    } else if request.last_selection.is_some_and(|s| s.stop_ui) {
        "stopUI"
    } else if request.last_selection.is_some() {
        "showUI_non_map"
    } else if request.suggestion_index.is_some() {
        "suggestion_available"
    } else if request.allows_hcp3_probe() {
        "waiting_for_map_probe"
    } else {
        "waiting_for_map_showUI"
    }
}

fn stream_body(id: &str, connection: Option<i64>) -> Vec<u8> {
    let mut fields = vec![("type",Value::int(111)),("uuid",Value::str(id))];
    if let Some(conn) = connection { fields.push(("streamConnectionID",Value::int(conn))); }
    bplist::encode(&Value::dict(vec![("streams",Value::array(vec![Value::dict(fields)]))]))
}

fn first_idr(data: &[u8], d: &Display) -> bool {
    let nals = crate::screen::annexb_nals(data);
    let Some(sps) = nals.iter().find(|n| crate::screen::nal_type(n)==7) else { return false; };
    crate::h264::sps_dimensions(sps)==Some((d.width as u32,d.height as u32))
        && nals.iter().any(|n| crate::screen::nal_type(n)==8 && n.len()>1)
        && nals.iter().any(|n| crate::screen::nal_type(n)==5 && n.len()>1)
}

// SETUP, its deferred CSeq and TEARDOWN must agree about the same allocation.
#[derive(Clone, Copy)]
struct InstrumentSlot<'a> {
    uuid: &'a str,
    connection: i64,
    strict: bool,
}

impl InstrumentSlot<'_> {
    // Echoes are optional. On ID9 dual panels and HCP3 probes, also check
    // aliases and duplicate fields that Value::get alone would hide.
    fn matches(self, value: &Value) -> bool {
        if self.strict {
            let Some(fields) = value.as_dict() else { return false; };
            if !panel_aliases_match(value, self.uuid) ||
                ["streams", "streamConnectionID", "type", "status", "dataPort"].iter().any(|key|
                    fields.iter().filter(|(k, _)| k.as_str() == Some(*key)).count() > 1) {
                return false;
            }
        } else if value.get("uuid").is_some_and(|v| !uuid_text(Some(v)).is_some_and(|id| same_uuid(&id, self.uuid))) {
            return false;
        }
        value.get("type").is_none_or(|v| v.as_int() == Some(111)) &&
            value.get("streamConnectionID").is_none_or(|v| v.as_int() == Some(self.connection))
    }
}

fn response_port(body: &Value, slot: InstrumentSlot<'_>) -> Result<u16,String> {
    let reply = setup_stream::select(body,111,false)?;
    if !slot.matches(reply) || slot.strict && !slot.matches(body) {
        return Err("mismatched type111 stream identity".into());
    }
    reply.get("dataPort").and_then(crate::airplay::valid_port)
        .ok_or_else(||"invalid type111 dataPort".into())
}

fn explicit_setup_rejection(reply: &crate::rtsp::RtspMessage) -> bool {
    reply.first_line.starts_with("RTSP/") && (400..500).contains(&reply.status()) &&
        reply.status() != 408 && reply.body.is_empty()
}

fn confirmed_setup(reply: &crate::rtsp::RtspMessage, slot: InstrumentSlot<'_>) -> bool {
    reply.status() == 200 && crate::resource_trace::validate_ack("CLUSTER_SETUP", reply).is_ok() &&
        bplist::parse_rtsp(&reply.body).is_ok_and(|body| response_port(&body, slot).is_ok())
}

struct Cleanup {
    display_index: usize,
    stream: RetiredStream,
    retired_round: Option<u64>,
    retired_show_revision: u64,
    failures: usize,
    retry_at: tokio::time::Instant,
    covered_round: Option<u64>,
    covered_card: u64,
    parked_at_show: Option<u64>,
    awaiting_setup: bool,
    is_probe: bool,
    probe_origin: Option<ProbeOrigin>,
}

#[derive(Clone, Copy)]
struct ProbeOrigin {
    main: u64,
    display_index: usize,
    selection: u64,
    show_revision: u64,
}

impl ProbeOrigin {
    fn idle_deadline(self, request: &Request, display: &Display, previous_main: u64,
        deferred_show: Option<u64>, now: Instant) -> Option<Instant> {
        // The replacement can already be live at the first poll, without an intervening wait.
        if !request.first_idr_written.load(Ordering::Acquire) && self.accepts_grant(request) &&
            (self.main != previous_main || deferred_show == Some(request.show_revision)) {
            Some(now + BMW_FIRST_IDR_WINDOW)
        } else {
            request.first_idr_deadline(display)
        }
    }

    fn accepts_grant(self, request: &Request) -> bool {
        request.has_live_grant() && request.display_index == Some(self.display_index) &&
            request.selection == self.selection && request.show_revision == self.show_revision.wrapping_add(1)
    }

    fn allocation_current(self, request: &Request) -> bool {
        request.selection == self.selection && (!request.has_live_grant() || self.accepts_grant(request))
    }

    fn first_idr_after_probe_work(self, request: &Request, display: &Display, ready_at: Instant) -> Option<Instant> {
        request.first_idr_deadline(display)
            .filter(|_| self.accepts_grant(request) && request.grant_since.is_some_and(|at| at <= ready_at))
            .map(|_| ready_at + BMW_FIRST_IDR_WINDOW)
    }

    fn first_frame_window(self, session: &ScreenSession, request: &Request)
        -> Option<((u64, u64, usize), Instant)> {
        if !self.accepts_grant(request) || request.first_idr_written.load(Ordering::Acquire) { return None; }
        let main = request.grant.as_deref().and_then(|grant| active_main_connection(session, grant));
        (main == Some(self.main)).then(|| ((self.main, request.show_revision, self.display_index),
            Instant::now() + BMW_FIRST_IDR_WINDOW))
    }
}

struct RetiredStream {
    connection: i64,
    late_setup: Option<crate::rtsp::DeferredReply>,
    // Stay ID-specific after a malformed or inconclusive SETUP reply, even
    // once its single-use CSeq receiver has been consumed.
    unconfirmed_setup: bool,
    recover_after_timeout: bool,
    sender_until_teardown: Option<Box<ScreenSender>>,
}

impl RetiredStream {
    fn pending(unconfirmed_setup: bool, connection: i64, late_setup: Option<crate::rtsp::DeferredReply>,
        recover_after_timeout: bool) -> Self {
        Self { connection, late_setup, unconfirmed_setup, recover_after_timeout,
            sender_until_teardown: None }
    }

    fn needs_connection_id(&self) -> bool {
        self.late_setup.is_some() || self.unconfirmed_setup
    }
}

struct ProbeRetirement {
    stream: RetiredStream,
    wrote_idr: bool,
    served_show: Option<u64>,
}

// A BMW IC can defer showUI until the driver opens the map. HCP3 only keeps
// these resources until its timeout TEARDOWN starts writing. Neither holds a
// frame, sampler task or feedback target.
struct IdleProbe<S> {
    origin: ProbeOrigin,
    wrote_idr: bool,
    lease: Option<InstrumentMainLease>,
    round: u64,
    card: u64,
    source: Arc<S>,
    stream: RetiredStream,
    peer: tokio::net::tcp::OwnedReadHalf,
}

impl<S> IdleProbe<S> {
    // An unselected probe still requires the original permanent lease.
    fn main_ready(&mut self, session: &ScreenSession, request: &Request, map: Option<MapStatus>) -> Result<bool, &'static str> {
        if request.selection != self.origin.selection ||
            (request.has_live_grant() && !self.origin.accepts_grant(request)) { return Err("selection_changed"); }
        if !map.is_some_and(|m| m.active && m.round == self.round) { return Err("map_changed"); }
        if self.peer_closed() { return Err("video_closed"); }
        if current_main_connection(session) != Some(self.origin.main) {
            let retain = request.has_live_grant() && bmw_map_session(session);
            match self.lease.as_mut().and_then(|lease| lease.after_main_change(session, retain)) {
                Some(Some(main)) => self.origin.main = main,
                Some(None) => return Ok(false),
                None => return Err("main_changed"),
            }
        }
        Ok(true)
    }

    fn peer_closed(&self) -> bool {
        // The video channel is outbound only. Check for EOF without a keepalive.
        match self.peer.try_read(&mut [0]) {
            Ok(n) => n == 0,
            Err(e) => !matches!(e.kind(), io::ErrorKind::WouldBlock | io::ErrorKind::Interrupted),
        }
    }
}

impl Cleanup {
    fn from_probe(origin: ProbeOrigin, round: u64, card: u64, retired: ProbeRetirement) -> Self {
        // A probe can serve the entire selected stream. Once that grant has
        // received its IDR, retirement belongs to it, not the pre-show probe.
        let revision = retired.served_show.unwrap_or(origin.show_revision);
        let mut cleanup = Self::new(retired.stream, origin.display_index, Some(round), revision, card);
        cleanup.is_probe = true;
        if retired.served_show.is_none() && (retired.wrote_idr || cleanup.stream.recover_after_timeout) {
            cleanup.probe_origin = Some(origin);
        }
        cleanup
    }

    // A stop followed by a new show can be coalesced into one watch update.
    // Only the new grant may start a fresh first-frame window after retirement.
    fn reselected_window(&self, session: &ScreenSession, current: &Request)
        -> Option<((u64, u64, usize), Instant)> {
        if !current.has_live_grant() || current.first_idr_written.load(Ordering::Acquire) ||
            current.selection == 0 || current.show_revision == self.retired_show_revision ||
            current.display_index != Some(self.display_index) { return None; }
        let main = active_main_connection(session, current.grant.as_deref()?)?;
        Some(((main, current.show_revision, self.display_index), Instant::now() + BMW_FIRST_IDR_WINDOW))
    }

    const DELAYS_MS: [u64; 3] = [250, 500, 1_000];

    fn new(stream: RetiredStream, display_index: usize, retired_round: Option<u64>, retired_show_revision: u64, retired_card: u64) -> Self {
        Self { display_index, stream, retired_round, retired_show_revision, failures: 0, retry_at: tokio::time::Instant::now(),
            covered_round: retired_round, covered_card: retired_card, parked_at_show: None,
            awaiting_setup: false, is_probe: false, probe_origin: None }
    }

    fn deadline(&mut self, show: u64, ready_route: Option<u64>, ready_card: u64) -> Option<tokio::time::Instant> {
        if let Some(parked_show) = self.parked_at_show {
            let new_route = ready_route.is_some_and(|route| self.covered_round.is_none_or(|old| route > old));
            if parked_show == show && !new_route && ready_card <= self.covered_card { return None; }
            self.covered_round = self.covered_round.max(ready_route);
            self.covered_card = self.covered_card.max(ready_card);
            self.parked_at_show = None;
            self.failures = 1;
            self.retry_at = tokio::time::Instant::now() + Duration::from_millis(Self::DELAYS_MS[0]);
        }
        Some(self.retry_at)
    }

    fn failed(&mut self, show_at_attempt: u64, error: &str) {
        // A failed follow-up is now on the normal retry schedule. A late
        // SETUP must not mistake this backoff for the earlier idless ACK wait.
        self.awaiting_setup = false;
        self.failures += 1;
        crate::emit_log(&format!("CLUSTER: type111 cleanup attempt {} rejected: {error}", self.failures));
        if let Some(delay) = Self::DELAYS_MS.get(self.failures - 1) {
            self.retry_at = tokio::time::Instant::now() + Duration::from_millis(*delay);
        } else {
            self.parked_at_show = Some(show_at_attempt);
        }
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum NavigationPhase {
    Cruising,
    Guiding { route: u64, receiver_epoch: u64, confirmed: bool },
}

impl NavigationPhase {
    fn from_route(route: Option<u64>, receiver_epoch: u64, confirmed: bool) -> Self {
        match route {
            Some(route) => Self::Guiding { route, receiver_epoch, confirmed },
            None => Self::Cruising,
        }
    }
}

fn instrument_phase(control: &crate::rtsp::RtspChannel, route: Option<u64>) -> Option<NavigationPhase> {
    let modes = control.bound_modes()?.try_lock()?;
    control.with_instrument_navigation(&modes, route, |confirmed|
        NavigationPhase::from_route(route, modes.navigation_receiver_epoch(), confirmed))
}

fn write_instrument_hint<S: MapSource>(control: &crate::rtsp::RtspChannel, modes: Option<&crate::modes::Modes>,
    phase: Option<NavigationPhase>, write: &mut dyn FnMut() -> io::Result<usize>) -> Option<io::Result<usize>> {
    let Some(phase) = phase else {
        // The initial capability hint can precede route confirmation. If a phase
        // became eligible while queued, let the worker send and record that phase.
        let now_eligible = modes.zip(S::projected_route()).is_some_and(|(modes, route)|
            control.with_instrument_navigation(modes, route, |_| ()).is_some());
        return (!now_eligible).then(write);
    };
    let modes = modes?;
    let route = match phase { NavigationPhase::Guiding { route, .. } => Some(route), NavigationPhase::Cruising => None };
    control.with_instrument_navigation(modes, route, |confirmed| {
        if phase != NavigationPhase::from_route(route, modes.navigation_receiver_epoch(), confirmed) {
            return None;
        }
        S::with_projected_route_write(route, write)
    }).flatten()
}

#[derive(Clone, Copy, PartialEq, Eq)]
struct EarlyGuidanceSuggestion {
    route: u64,
    receiver_epoch: u64,
    round: u64,
    connection: u64,
}

#[derive(Clone, Copy, PartialEq, Eq)]
struct ForegroundMapAck {
    entry: i64,
    connection: u64,
    route: Option<u64>,
}

struct ForegroundMapContext {
    foreground: fn() -> i64,
    received: watch::Receiver<Option<ForegroundMapAck>>,
}

#[derive(Default)]
struct SuggestionState {
    active_round: Option<u64>,
    suggested_round: Option<u64>,
    suggested_main: Option<(u64, u64)>,
    selection: u64,
    show_round: Option<(u64, u64)>,
    last_suggested_route: Option<u64>,
    suggested_while_guiding: bool,
    early_guidance: Option<EarlyGuidanceSuggestion>,
    suggested_after_context: Option<(u64, ForegroundMapAck)>,
}

impl SuggestionState {
    fn phase_changed(&self, phase: Option<NavigationPhase>) -> bool {
        match phase {
            Some(NavigationPhase::Guiding { route, .. }) => self.last_suggested_route.is_none_or(|last| route > last),
            Some(NavigationPhase::Cruising) => self.suggested_while_guiding,
            None => false,
        }
    }

    fn confirmation_retry(&self, round: u64, connection: u64, phase: Option<NavigationPhase>) -> bool {
        let Some(NavigationPhase::Guiding { route, receiver_epoch, confirmed: true }) = phase else { return false; };
        self.early_guidance == Some(EarlyGuidanceSuggestion { route, receiver_epoch, round, connection })
    }

    fn mark_suggested(&mut self, round: u64, connection: u64, phase: Option<NavigationPhase>) {
        self.suggested_round = Some(round);
        self.suggested_main = Some((round, connection));
        match phase {
            Some(NavigationPhase::Guiding { route, receiver_epoch, confirmed }) => {
                if confirmed || self.last_suggested_route != Some(route) {
                    self.early_guidance = (!confirmed).then_some(
                        EarlyGuidanceSuggestion { route, receiver_epoch, round, connection });
                }
                self.last_suggested_route = Some(route);
                self.suggested_while_guiding = true;
            }
            Some(NavigationPhase::Cruising) => {
                self.early_guidance = None;
                self.suggested_while_guiding = false;
            }
            None => {}
        }
    }

    fn needs_update(&self, desired: &Request) -> bool {
        desired.selection != self.selection ||
            (desired.has_live_grant() && self.show_round.is_none_or(|(revision, _)| revision != desired.show_revision))
    }

    fn observe(&mut self, desired: &Request, status: MapStatus, cleanup: Option<&Cleanup>) {
        let current_round = status.active.then_some(status.round);
        if desired.selection != self.selection {
            self.early_guidance = None;
            let granted_round = self.show_round.filter(|(revision, _)| *revision == desired.revoked_show_revision)
                .map(|(_, round)| round);
            let stopped_round = match cleanup {
                Some(cleanup) if desired.revoked_show_revision <= cleanup.retired_show_revision =>
                    cleanup.retired_round.or(granted_round).or(self.active_round).or(current_round),
                Some(_) => granted_round.or(current_round).or(self.active_round),
                None => granted_round.or(self.active_round).or(current_round),
            };
            self.suggested_round = self.suggested_round.max(stopped_round);
            self.selection = desired.selection;
        }
        self.active_round = current_round.or(self.active_round);
        if desired.has_live_grant() {
            self.early_guidance = None;
            if self.show_round.is_none_or(|(revision, _)| revision != desired.show_revision) {
                if let Some(round) = current_round {
                    self.show_round = Some((desired.show_revision, round));
                }
            }
            if cleanup.is_none() {
                self.suggested_round = self.suggested_round.max(self.active_round);
            }
        }
    }
}

struct ProbeAttempt {
    target: (u64, u64, u64),
    attempts: u8,
    retry_at: Instant,
}

#[derive(Clone, Copy)]
struct ProbeHint {
    main: u64,
    round: u64,
}

#[derive(PartialEq, Eq)]
enum ProbeSetupProgress {
    NotWritten,
    PresentationSuperseded,
    Written,
}

fn claim_probe_attempt(previous: &mut Option<ProbeAttempt>, target: (u64, u64, u64)) -> bool {
    let now = Instant::now();
    let attempts = match previous.as_ref().filter(|attempt| attempt.target == target) {
        Some(attempt) if attempt.attempts >= 2 || now < attempt.retry_at => return false,
        Some(attempt) => attempt.attempts + 1,
        None => 1,
    };
    *previous = Some(ProbeAttempt { target, attempts, retry_at: now + Duration::from_secs(1) });
    true
}

async fn run<S: MapSource>(displays: Vec<Display>, session: Arc<ScreenSession>, mut rx: watch::Receiver<Request>,
    open_source: fn(&Display, u64, u64) -> Option<S>, map_status: fn() -> MapStatus,
    mut map_context: Option<ForegroundMapContext>, probe_after_suggestion: bool) {
    let suggestion_target = displays.iter().enumerate().find(|(_, display)| !display.suggest_urls.is_empty());
    let hcp3 = rx.borrow().hcp3_receiver;
    let probe_before_show = probe_after_suggestion || rx.borrow().allows_hcp3_probe();
    let probe_target = if hcp3 { displays.first().map(|panel| (0, panel)) } else { suggestion_target };
    let mut suggestion = SuggestionState::default();
    let mut image_probe = None;
    let mut pending_cleanup: Option<Cleanup> = None;
    let mut failed_attempt = None;
    let mut receiver_retried_attempt = None;
    let mut first_write_retry = None;
    let mut recovery_window = None;
    let mut recovered_show = None;
    let mut late_map = LateMapWindow::default();
    let mut selection_notice = None;
    let mut reported_no_selection = false;
    let mut probed = false;
    let mut probe_hint = None;
    let mut previous_probe_attempt: Option<ProbeAttempt> = None;
    let mut handoff_first_deadline = None;
    let mut retiring_probe: Option<(ProbeOrigin, tokio::task::JoinHandle<()>)> = None;
    let mut idle_probe: Option<IdleProbe<S>> = None;
    let mut late_setup_reply = None;
    let mut reported_probe_waits = Vec::new();
    let mut reported_show = 0;
    let mut deferred_show_for_main: Option<u64> = None;
    let mut main_ready_deadline: Option<(u64, Instant)> = None;
    while session.session_is_live() {
        if hcp3 && rx.has_changed().is_err() { return; }
        let desired = rx.borrow_and_update().clone();
        let context_ack = map_context.as_mut().and_then(|context| *context.received.borrow_and_update());
        // A cancelled blocking sample still owns its encoder, but it need not
        // delay the old socket's TEARDOWN. Both must retire before another SETUP.
        if let (None, Some((origin, worker))) = (&pending_cleanup, retiring_probe.as_mut()) {
            tokio::select! {
                _ = wait_for_instrument_session_end(&session) => return,
                _ = worker => {
                    let current = rx.borrow().clone();
                    if current.selection != origin.selection && current.has_live_grant() {
                        // A stop and new show can coalesce. Only the new grant
                        // gets a startup budget, independent of the old main/card.
                        if current.display_index.and_then(|i| displays.get(i))
                            .and_then(|d| current.first_idr_deadline(d)).is_some() {
                            if let Some(main) = current.grant.as_deref().and_then(|g| active_main_connection(&session, g)) {
                                handoff_first_deadline = current.display_index.map(|index|
                                    ((main, current.show_revision, index), Instant::now() + BMW_FIRST_IDR_WINDOW));
                            } else {
                                deferred_show_for_main = Some(current.show_revision);
                            }
                        }
                    } else if let Some(window) = origin.first_frame_window(&session, &current) {
                        handoff_first_deadline = Some(window);
                    }
                    retiring_probe = None;
                }
                change = rx.changed() => if change.is_err() { return; },
            }
            continue;
        }
        if let Some((cseq, sent_at)) = selection_notice {
            if desired.has_live_grant() || desired.selection != 0 {
                selection_notice = None;
            } else if Instant::now().saturating_duration_since(sent_at) >= Duration::from_secs(2) {
                crate::emit_log(&format!("CLUSTER: RTSP#{} BMW instrument selection not received after suggestUI CSeq={cseq}; waiting for showUI",
                    session.control.trace_id()));
                selection_notice = None;
                reported_no_selection = true;
            }
        }
        let waiting_hcp3 = desired.allows_hcp3_probe() && !probed && desired.last_selection.is_none() &&
            previous_probe_attempt.as_ref().is_none_or(|attempt| attempt.attempts < 2);
        let status = (waiting_hcp3 || suggestion_target.is_some() || pending_cleanup.is_some() ||
            desired.has_live_grant()).then(map_status);
        late_map.observe(&desired, status);
        if let Some(mut idle) = idle_probe.take() {
            if hcp3 && !desired.has_live_grant() && desired.selection == idle.origin.selection {
                let display = &displays[idle.origin.display_index];
                let connection = idle.stream.connection;
                let outcome = tokio::select! {
                    biased;
                    _ = wait_for_instrument_session_end(&session) => return,
                    result = expire_hcp3_probe(display, &session, &rx, idle.origin, connection) => result,
                };
                match outcome {
                    Ok(Hcp3Expiry::Recheck) => {
                        // Re-read the grant, main and map before resuming. A coalesced
                        // stop/show must still retire this socket before the next SETUP.
                        idle_probe = Some(idle);
                    }
                    Ok(Hcp3Expiry::Retired) => {
                        crate::emit_log(&format!("HCP3-CLUSTER: RTSP#{} unselected probe retired connection={connection}",
                            session.control.trace_id()));
                    }
                    Err(error) => {
                        // Never reuse a socket once retirement might have reached
                        // the peer. Count this attempt against the normal retry budget.
                        let mut cleanup = Cleanup::from_probe(idle.origin, idle.round, idle.card,
                            ProbeRetirement { stream: idle.stream, wrote_idr: idle.wrote_idr, served_show: None });
                        cleanup.failed(desired.show_revision, &error);
                        pending_cleanup = Some(cleanup);
                    }
                }
                continue;
            }
            let previous_main = idle.origin.main;
            let ready = idle.main_ready(&session, &desired, status);
            if ready == Ok(false) {
                deferred_show_for_main = desired.has_live_grant().then_some(desired.show_revision);
                idle_probe = Some(idle);
                tokio::select! {
                    _ = wait_for_instrument_session_end(&session) => return,
                    changed = rx.changed() => if changed.is_err() { return; },
                    _ = tokio::time::sleep(Duration::from_millis(100)) => (),
                }
                continue;
            }
            let reason = ready.err();
            if reason.is_none() && !desired.has_live_grant() {
                idle_probe = Some(idle);
            } else {
                let origin = idle.origin;
                let display = &displays[origin.display_index];
                let trace = session.control.trace_id();
                let conn = idle.stream.connection;
                let mut allocation = Some(idle.stream);
                if let Some(reason) = reason {
                    crate::emit_log(&format!("CLUSTER-PROBE: RTSP#{trace} retiring idle type111 connection={conn} reason={reason}"));
                } else if let Some(grant) = desired.grant.as_ref() {
                    let deadline = origin.idle_deadline(&desired, display, previous_main,
                        deferred_show_for_main.take(), Instant::now());
                    crate::emit_log(&format!("CLUSTER-PROBE: RTSP#{trace} late showUI revision={} reusing idle type111 connection={conn} requesting live IDR", desired.show_revision));
                    let result = tokio::select! {
                        biased;
                        _ = wait_for_instrument_session_end(&session) => return,
                        result = stream(display, &session, &rx, grant, origin.main, idle.source, idle.round,
                            desired.show_revision, StreamStart::Probe { card: idle.card, overlap: None, lease: idle.lease },
                            deadline, map_status, &mut allocation) => result,
                    };
                    if let Err(error) = result {
                        crate::emit_log(&format!("CLUSTER-PROBE: RTSP#{trace} resumed type111 stopped: {}", error.detail()));
                    }
                }
                if let Some(stream) = allocation {
                    let served_show = (reason.is_none() && desired.first_idr_written.load(Ordering::Acquire))
                        .then_some(desired.show_revision);
                    pending_cleanup = Some(Cleanup::from_probe(origin, idle.round, idle.card,
                        ProbeRetirement { stream, wrote_idr: idle.wrote_idr || served_show.is_some(), served_show }));
                }
                continue;
            }
        }
        let ready_round = status.and_then(MapStatus::ready_round);
        if probe_before_show && desired.has_live_grant() && desired.show_revision > reported_show {
            reported_show = desired.show_revision;
            crate::emit_log(&format!("CLUSTER-PROBE: RTSP#{} instrument showUI accepted revision={} setup_written={}",
                session.control.trace_id(), desired.show_revision, probed));
        }
        if probe_before_show && !probed {
            let reason = if desired.has_live_grant() {
                Some("receiver_selected")
            } else if desired.selection != 0 {
                Some("receiver_stopped")
            } else if ready_round.is_none() {
                Some("map_not_ready")
            } else if !main_snapshot(&session.params.pipeline, |p| p.control_ready) || current_main_connection(&session).is_none() {
                Some("main_not_ready")
            } else if !hcp3 && probe_hint.is_none() {
                Some("suggest_ui_not_written")
            } else {
                None
            };
            if let Some(reason) = reason.filter(|reason| !reported_probe_waits.contains(reason)) {
                reported_probe_waits.push(reason);
                crate::emit_log(&format!("CLUSTER-PROBE: RTSP#{} deferred reason={reason}", session.control.trace_id()));
            }
        }
        let card = status.map_or(0, |status| status.card);
        let cleanup_card = if ready_round.is_some() && desired.has_live_grant() { card } else { 0 };
        if let Some(status) = status {
            suggestion.observe(&desired, status, pending_cleanup.as_ref());
        }
        let mut retry_at = None;
        if let Some(cleanup) = pending_cleanup.as_mut() {
            let display = &displays[cleanup.display_index];
            let connection = cleanup.stream.connection;
            let slot = display.slot(connection, hcp3);
            let strict_setup = slot.strict;
            let rejected = |reply: &crate::rtsp::RtspMessage| {
                if strict_setup { explicit_setup_rejection(reply) } else { reply.status() != 200 }
            };
            let consume_setup = |stream: &mut RetiredStream, reply: &crate::rtsp::RtspMessage| {
                // Consume the CSeq once. Only a confirmed allocation permits
                // falling back to UUID-only retirement on these receivers.
                stream.late_setup = None;
                stream.unconfirmed_setup = strict_setup && !confirmed_setup(reply, slot);
                if stream.unconfirmed_setup {
                    let profile = if hcp3 { "HCP3" } else { "ID9" };
                    crate::emit_log(&format!("CLUSTER: RTSP#{} unconfirmed late {profile} SETUP status={} retaining type111 connection={connection}",
                        session.control.trace_id(), reply.status()));
                }
            };
            let reply = late_setup_reply.take().or_else(|| cleanup.stream.late_setup.as_ref().and_then(|setup| setup.take_reply()));
            if let Some(reply) = reply {
                if rejected(&reply) && !cleanup.stream.recover_after_timeout {
                    if desired.revoked_show_revision != 0 {
                        if let Some(window) = cleanup.reselected_window(&session, &desired) {
                            handoff_first_deadline = Some(window);
                        }
                    }
                    pending_cleanup = None;
                    continue;
                }
                consume_setup(&mut cleanup.stream, &reply);
                // A late success during an active retry batch must not erase a
                // failed TEARDOWN or consume the next show's retry opportunity.
                if cleanup.awaiting_setup || (cleanup.is_probe && !strict_setup) || cleanup.parked_at_show.is_some() {
                    cleanup.awaiting_setup = false;
                    cleanup.failures = 0;
                    cleanup.parked_at_show = None;
                    cleanup.retry_at = tokio::time::Instant::now();
                }
            }
            retry_at = cleanup.deadline(desired.show_revision, ready_round, cleanup_card);
            if retry_at.is_some_and(|at| at <= tokio::time::Instant::now()) {
                // Cleanup is owned by the retired allocation, independent of UI and main-stream grants.
                cleanup.covered_round = cleanup.covered_round.max(ready_round);
                let received = parking_lot::Mutex::new(None);
                let outcome = {
                    let cancel = cleanup.stream.late_setup.as_ref().map(|setup| async {
                        if let Some(reply) = setup.wait_for_reply().await {
                            let refused = rejected(&reply);
                            *received.lock() = Some(reply);
                            if refused { return; }
                        }
                        std::future::pending().await
                    });
                    let release = release_stream(display, &session, connection, cleanup.stream.needs_connection_id(), cancel);
                    tokio::pin!(release);
                    loop {
                        tokio::select! {
                            _ = wait_for_instrument_session_end(&session) => return,
                            outcome = &mut release => break outcome,
                            change = rx.changed() => {
                                if change.is_err() { return; }
                                let current = rx.borrow_and_update().clone();
                                if suggestion.needs_update(&current) {
                                    suggestion.observe(&current, map_status(), Some(cleanup));
                                }
                            }
                        }
                    }
                };
                // The final ACK and a newly registered selection may wake the worker together.
                let current = rx.borrow_and_update().clone();
                // A real grant that arrived after this attempt began still owns
                // one wakeup if cleanup parks. Duplicates keep the same revision.
                let covered_show = if current.has_live_grant() { desired.show_revision } else { current.show_revision };
                if suggestion.needs_update(&current) {
                    suggestion.observe(&current, map_status(), Some(cleanup));
                }
                let reply = received.into_inner().or_else(|| {
                    cleanup.stream.late_setup.as_ref().and_then(|setup| setup.take_reply())
                });
                let outcome = outcome.and_then(|ack| {
                    // Both replies belong to this control reader. A probe and a
                    // selected stream have the same allocation/retirement ordering.
                    let confirmed = reply.as_ref().is_some_and(|setup|
                        setup.response_order < ack.response_order && confirmed_setup(setup, slot));
                    validate_teardown(&ack, slot, cleanup.stream.needs_connection_id() && !confirmed)
                });
                if reply.as_ref().is_some_and(rejected) {
                    late_setup_reply = reply;
                    continue;
                }
                if let (Some(setup), Err(error)) = (&reply, &outcome) {
                    if cleanup.is_probe && !strict_setup {
                        late_setup_reply = reply;
                    } else {
                        // A 5xx/408 or ambiguous 4xx still owns the allocation.
                        // Consume it here so the late-reply wakeup cannot undo
                        // this failed TEARDOWN's backoff on the next iteration.
                        consume_setup(&mut cleanup.stream, setup);
                        cleanup.failed(covered_show, error);
                    }
                    continue;
                }
                match outcome {
                    Ok(TeardownAck::AwaitSetup) if cleanup.stream.late_setup.is_none() => {
                        // The receiver already returned an ambiguous SETUP.
                        // No further SETUP reply can make this idless ACK safe.
                        cleanup.failed(covered_show, "missing streamConnectionID for unconfirmed type111 SETUP");
                    }
                    Ok(TeardownAck::AwaitSetup) => {
                        // A successful idless ACK before SETUP cannot prove retirement.
                        // Keep the original CSeq alive and wake on its reply, even when
                        // both replies were already queued in the same read.
                        // A new show/card is not evidence about the old allocation.
                        // If SETUP never replies, allow one ID-specific check after
                        // the normal reply timeout, then park as for exhausted retries.
                        if cleanup.awaiting_setup {
                            cleanup.parked_at_show = Some(covered_show);
                            cleanup.covered_card = cleanup.covered_card.max(cleanup_card);
                        } else {
                            cleanup.awaiting_setup = true;
                            cleanup.retry_at = tokio::time::Instant::now() + crate::rtsp::RtspChannel::SCREEN_SETUP_TIMEOUT;
                        }
                        late_setup_reply = reply;
                    }
                    Ok(TeardownAck::Retired) => {
                        crate::emit_log(&format!("CLUSTER: type111 stream TEARDOWN accepted RTSP#{} connection={}",
                            session.control.trace_id(), cleanup.stream.connection));
                        if let Some(window) = cleanup.reselected_window(&session, &current) {
                            handoff_first_deadline = Some(window);
                        }
                        if let Some(origin) = cleanup.probe_origin {
                            if cleanup.stream.recover_after_timeout {
                                let map = map_status();
                                let same_show = origin.accepts_grant(&current) && map.active &&
                                    Some(map.round) == cleanup.retired_round &&
                                    recovered_show != Some(current.show_revision);
                                if same_show {
                                    if let Some((_, deadline)) = origin.first_frame_window(&session, &current) {
                                        recovery_window = Some((current.show_revision, deadline, Some((origin.main, map.round))));
                                        failed_attempt = None;
                                        first_write_retry = None;
                                        crate::emit_log(&format!("CLUSTER-PROBE: RTSP#{} retired delayed probe; retrying the same show once",
                                            session.control.trace_id()));
                                    }
                                }
                            } else if let Some(window) = origin.first_frame_window(&session, &current) {
                                handoff_first_deadline = Some(window);
                                crate::emit_log(&format!("CLUSTER-PROBE: RTSP#{} retired probe stream; starting formal first-frame window",
                                    session.control.trace_id()));
                            }
                        }
                        if !cleanup.is_probe && cleanup.stream.recover_after_timeout && current.has_live_grant() &&
                            !current.first_idr_written.load(Ordering::Acquire) &&
                            current.show_revision == cleanup.retired_show_revision &&
                            recovered_show != Some(current.show_revision) {
                            recovery_window = Some((current.show_revision, Instant::now() + BMW_FIRST_IDR_WINDOW, None));
                            failed_attempt = None;
                            first_write_retry = None;
                        }
                        pending_cleanup = None;
                    },
                    Err(error) => cleanup.failed(covered_show, &error),
                }
                continue;
            }
        }
        if let (Some((_, suggest_display)), Some(status)) = (suggestion_target, status) {
            // Once the BMW instrument leaves the map, its next showUI owns the return.
            let bmw_ic = suggest_display.bmw_instrument;
            let may_suggest = !bmw_ic || desired.selection == 0;
            if may_suggest && !desired.has_live_grant() && pending_cleanup.is_none() && status.active && status.ready {
                let phase = bmw_ic.then(S::projected_route).flatten()
                    .and_then(|route| instrument_phase(&session.control, route));
                let needs_hint = suggestion.suggested_round != Some(status.round) || suggestion.phase_changed(phase);
                // BMW's foreground map already refreshes the context for each
                // main connection. Let that acknowledgement drive its hint.
                let replacement_can_suggest = || !bmw_ic || map_context.as_ref().is_none_or(|context| (context.foreground)() <= 0);
                let matching_context = |context: &ForegroundMapContext, ack: Option<ForegroundMapAck>, connection| {
                    let Some(NavigationPhase::Guiding { route, .. }) = phase else { return None; };
                    let ack = ack?;
                    (ack.connection == connection && ack.route.is_none_or(|known| known == route) &&
                        suggestion.suggested_after_context.is_none_or(|(last_route, last_ack)|
                            last_route != route && last_ack != ack) &&
                        (context.foreground)() == ack.entry).then_some((route, ack))
                };
                if let Some((connection, confirmation_retry, main_replaced)) =
                    current_main_connection(&session).and_then(|connection| {
                        let confirmation_retry = suggestion.confirmation_retry(status.round, connection, phase);
                        let context_retry = map_context.as_ref().is_some_and(|context|
                            matching_context(context, context_ack, connection).is_some());
                        let main_replaced = desired.selection == 0 && replacement_can_suggest() &&
                            suggestion.suggested_main.is_some_and(|(round, last)| round == status.round && last != connection);
                        (needs_hint || main_replaced || confirmation_retry || context_retry)
                            .then_some((connection, confirmation_retry, main_replaced))
                    }) {
                    let probe = image_probe.get_or_insert_with(|| {
                        let display = suggest_display.clone();
                        let holding_probe = idle_probe.is_some();
                        tokio::task::spawn_blocking(move || {
                            (holding_probe || S::has_image(&display, card)).then(|| (card, Instant::now()))
                        })
                    });
                    // A receiver's own showUI must be able to proceed while the probe is in flight.
                    let result = tokio::select! {
                        result = probe => result.ok().flatten(),
                        changed = rx.changed() => {
                            if changed.is_err() { return; }
                            continue;
                        }
                    };
                    image_probe = None;
                    if let Some((sampled_card, at)) = result.filter(|(sampled_card, _)| *sampled_card == card) {
                        let covered_context = parking_lot::Mutex::new(None);
                        let check = |write: &mut dyn FnMut() -> io::Result<usize>| {
                            if rx.borrow().selection != desired.selection { return None; }
                            let nav_modes = if bmw_ic { session.control.bound_modes() } else { None };
                            with_current_main_modes(&session, connection, nav_modes, |modes| {
                                let map = map_status();
                                if map.ready_round() != Some(status.round) || map.card != sampled_card ||
                                    at.elapsed() >= Duration::from_secs(1) { return None; }
                                // Hold the selection only around the nonblocking write.
                                let current = rx.borrow();
                                if current.selection != desired.selection || current.has_live_grant() { return None; }
                                if !bmw_ic { return Some(write()); }
                                // A context reply can arrive while sampling or waiting for the writer.
                                // Keep the latest reply stable through the first nonblocking write.
                                let received = map_context.as_ref().map(|context| context.received.borrow());
                                let covered = map_context.as_ref().and_then(|context|
                                    matching_context(context, received.as_deref().copied().flatten(), connection));
                                if covered.is_none() && !needs_hint && !confirmation_retry &&
                                    !(main_replaced && replacement_can_suggest()) { return None; }
                                let result = write_instrument_hint::<S>(&session.control, modes, phase, write);
                                if covered.is_some() && result.as_ref().is_some_and(|result|
                                    result.as_ref().is_ok_and(|count| *count > 0)) {
                                    *covered_context.lock() = covered;
                                }
                                result
                            })
                        };
                        let idle_selection = idle_probe.as_ref().map(|_| rx.clone());
                        let (started, cseq) = suggest_ui(&session, &suggest_display.suggest_urls, &check, idle_selection).await;
                        if started {
                            suggestion.mark_suggested(status.round, connection, phase);
                            if main_replaced {
                                crate::emit_log(&format!("CLUSTER: RTSP#{} repeated map suggestion for new main connection={connection} CSeq={cseq:?}",
                                    session.control.trace_id()));
                            }
                            if let Some((route, ack)) = covered_context.into_inner() {
                                suggestion.suggested_after_context = Some((route, ack));
                                if !needs_hint && !confirmation_retry && !main_replaced {
                                    crate::emit_log(&format!("CLUSTER: RTSP#{} repeated BMW map suggestion after map context CSeq={cseq:?} route={route}",
                                        session.control.trace_id()));
                                }
                            }
                            if let (true, Some(cseq), Some(NavigationPhase::Guiding { route, .. })) =
                                (confirmation_retry, cseq, phase) {
                                crate::emit_log(&format!("CLUSTER: RTSP#{} repeated BMW map suggestion after navigation confirmation CSeq={cseq} route={route}",
                                    session.control.trace_id()));
                            }
                        }
                        if bmw_ic && !reported_no_selection && selection_notice.is_none() {
                            selection_notice = cseq.map(|cseq| (cseq, Instant::now()));
                        }
                        if probe_after_suggestion && !probed && cseq.is_some() {
                            probe_hint = Some(ProbeHint { main: connection, round: status.round });
                        }
                    }
                }
            }
        }
        // No URL was offered on this HCP3. Never manufacture suggestUI or a map
        // grant. The real, verified encoder sample below is the preflight.
        let candidate = if hcp3 {
            ready_round.filter(|_| waiting_hcp3 && card != 0).and_then(|round|
                current_main_connection(&session).map(|main| ProbeHint { main, round }))
        } else { probe_hint };
        if let (Some((index, display)), Some(hint)) = (probe_target, candidate) {
            let ProbeHint { main: connection, round } = hint;
            let status = map_status();
            let awaiting_selection = {
                let selection = rx.borrow();
                selection.selection == 0 && !selection.has_live_grant()
            };
            let target_current = awaiting_selection && (!hcp3 || status.card == card) &&
                status.ready_round() == Some(round) && current_main_connection(&session) == Some(connection) &&
                main_snapshot(&session.params.pipeline, |p| p.control_ready);
            if pending_cleanup.is_none() && target_current &&
                claim_probe_attempt(&mut previous_probe_attempt, (connection, round, status.card)) {
                if hcp3 {
                    crate::emit_log(&format!("HCP3-CLUSTER: RTSP#{} preflight=empty_suggestions main={connection} round={round} card={} grant=false",
                        session.control.trace_id(), status.card));
                }
                let origin = ProbeOrigin { main: connection, display_index: index, selection: desired.selection,
                    show_revision: desired.show_revision };
                let mut retired = None;
                let mut sampler = None;
                let mut setup_progress = ProbeSetupProgress::NotWritten;
                let result = tokio::select! {
                    biased;
                    _ = wait_for_instrument_session_end(&session) => return,
                    result = probe_instrument_first_frame(
                        display, &session, &rx, origin, status, open_source, map_status, &mut retired, &mut setup_progress, &mut sampler, &mut idle_probe,
                    ) => result,
                };
                match setup_progress {
                    ProbeSetupProgress::PresentationSuperseded => {
                        // Keep the existing cooldown. Only sampling obsolete geometry is free.
                        if let Some(attempt) = previous_probe_attempt.as_mut() {
                            attempt.attempts -= 1;
                        }
                    }
                    ProbeSetupProgress::Written => probed = true,
                    ProbeSetupProgress::NotWritten => {}
                }
                if probed { probe_hint = None; }
                crate::emit_log(&format!("CLUSTER-PROBE: RTSP#{} finished {result:?}", session.control.trace_id()));
                if hcp3 && idle_probe.is_some() { continue; }
                if let Some(sampler) = sampler {
                    retiring_probe = Some((origin, sampler));
                    if retired.is_none() { continue; }
                }
                if let Some(retired) = retired {
                    pending_cleanup = Some(Cleanup::from_probe(origin, round, status.card, retired));
                    continue;
                }
                if !probed {
                    let current = rx.borrow().clone();
                    if let Some(window) = origin.first_frame_window(&session, &current) {
                        handoff_first_deadline = Some(window);
                        continue;
                    }
                }
            }
        }
        if !desired.has_live_grant() {
            deferred_show_for_main = None;
            main_ready_deadline = None;
        }
        if let (None, Some(grant), Some(round), Some(display_index)) =
            (&pending_cleanup, desired.grant.as_ref(), ready_round, desired.display_index) {
            let display = &displays[display_index];
            let main = active_main_connection(&session, grant);
            if main.is_none() && desired.first_idr_deadline(display).is_some() {
                deferred_show_for_main = Some(desired.show_revision);
            } else if main.is_some() && deferred_show_for_main == Some(desired.show_revision) {
                deferred_show_for_main = None;
                main_ready_deadline = Some((desired.show_revision, Instant::now() + BMW_FIRST_IDR_WINDOW));
                crate::emit_log(&format!(
                    "CLUSTER: RTSP#{} main ready after deferred showUI revision={}; opening type111 window",
                    session.control.trace_id(), desired.show_revision
                ));
            }
            let initial_deadline = desired.first_idr_deadline(display).map(|deadline| {
                let deadline = main_ready_deadline
                    .filter(|(rev, _)| *rev == desired.show_revision)
                    .map_or(deadline, |(_, ready_end)| deadline.max(ready_end));
                handoff_first_deadline.filter(|(attempt, _)|
                    Some(*attempt) == main.map(|main| (main, desired.show_revision, display_index)))
                    .map_or(deadline, |(_, handoff)| deadline.max(handoff))
            });
            let recovering = initial_deadline.is_some() && !before_first_idr_deadline(initial_deadline) &&
                recovered_show != Some(desired.show_revision);
            let recovery_matches = |&(show, _, scope): &(u64, Instant, Option<(u64, u64)>)| {
                show == desired.show_revision && scope.is_none_or(|(connection, source_round)|
                    main == Some(connection) && round == source_round)
            };
            // A duplicate show during discovery must not create a second, unscoped
            // recovery window, even if it arrived before the first usable sample.
            let window_wait = status.is_some_and(|map| late_map.owns_recovery(&desired, map));
            if recovering && main.is_some() && !window_wait &&
                !recovery_window.as_ref().is_some_and(recovery_matches) &&
                !late_map.window.is_some_and(|(show, ..)| show == desired.show_revision) {
                let now = Instant::now();
                if let Some(at) = desired.first_idr_recovery_request {
                    let end = at + BMW_FIRST_IDR_RECOVERY_WAIT;
                    if now < end {
                        recovery_window = Some((desired.show_revision, end.min(now + BMW_FIRST_IDR_WINDOW), None));
                        failed_attempt = None;
                        first_write_retry = None;
                    }
                }
            }
            let first_deadline = if recovering {
                recovery_window.filter(recovery_matches)
                    .filter(|&(_, end, _)| !window_wait || Instant::now() < end)
                    .map(|(_, end, _)| end)
                    .or_else(|| late_map.deadline(&desired, status?, main?, Instant::now()))
                    .or(initial_deadline)
            } else { initial_deadline };
            let attempt = main
                .map(|connection| (connection, desired.show_revision, round, card))
                .filter(|_| late_map.exhausted_show != Some(desired.show_revision))
                .filter(|_| before_first_idr_deadline(first_deadline));
            let failure = failed_attempt.filter(|(failed, _)| Some(*failed) == attempt);
            // Dynamic IDC23 UUIDs use request_stream_retry, just like other
            // displays without the fixed MGU first-IDR recovery deadline.
            let retry_after_failure = display.id9_dual_panel || hcp3;
            let receiver_retry = !same_uuid(&display.uuid, BMW_IC_UUID) && failure.is_some_and(|(failed, retry_since)|
                receiver_retried_attempt != Some(failed) && first_write_retry.is_none_or(|(retried, _)| retried != failed) &&
                    desired.stream_retry_request.is_some_and(|at| if retry_after_failure { at > retry_since } else { at >= retry_since }));
            let attempt = attempt.filter(|_| failure.is_none() || receiver_retry);
            retry_at = first_write_retry.and_then(|(retried, at)| {
                (attempt == Some(retried) && at > tokio::time::Instant::now()).then_some(at)
            });
            if let Some((show, at)) = late_map.rejected {
                if show == desired.show_revision && at > tokio::time::Instant::now() {
                    retry_at = Some(retry_at.map_or(at, |other| other.max(at)));
                }
            }
            if let (None, Some(attempt @ (main_connection, ..))) = (retry_at, attempt) {
                let started_at = Instant::now();
                let options = desired.map_options.unwrap_or_default();
                let presentation = desired.presentation(display);
                let d = Display { safe: presentation.safe, background: presentation.background, ..display.clone() };
                let source_display = d.clone();
                let options_revision = desired.options_revision;
                let keyframe = desired.keyframe;
                let source = tokio::task::spawn_blocking(move || {
                    if !before_first_idr_deadline(first_deadline) { return None; }
                    let encoder = Arc::new(open_source(&source_display, round, card)?);
                    if !encoder.set_presentation(presentation) { return None; }
                    if !before_first_idr_deadline(first_deadline) { return None; }
                    let map = map_status();
                    let sampled_at = Instant::now();
                    let bytes = encoder.sample(Sample::First(options))?;
                    let guidance = encoder.sampled_guidance().unwrap_or(map.guidance);
                    let binding = encoder.supports_card_rebind().then_some((card, map.scene));
                    first_idr(&bytes, &source_display).then_some((encoder, MapFrame { bytes, options_revision, guidance, sampled_at, keyframe }, binding))
                }).await.ok().flatten();
                if let Some((encoder, first, binding)) = source {
                    if receiver_retry {
                        receiver_retried_attempt = Some(attempt);
                        failed_attempt = None;
                        crate::emit_log(&format!("CLUSTER: retrying type111 after receiver request uuid={}", display.uuid));
                    }
                    let recovery_attempt = recovering && before_first_idr_deadline(first_deadline);
                    if recovery_attempt && window_wait {
                        crate::emit_log(&format!("CLUSTER: late projected map sampled show={} card={card} checking type111 SETUP",
                            desired.show_revision));
                    }
                    let mut retired = None;
                    let result = stream(&d,&session,&rx,grant,main_connection,encoder,round,
                        desired.show_revision,StreamStart::Setup { first, binding },first_deadline,map_status,&mut retired).await;
                    // A disappearing window can veto the sample before SETUP.
                    // Do not spend the delayed opportunity on that preflight.
                    let allocated = retired.is_some() || desired.first_idr_written.load(Ordering::Acquire);
                    let rejected = initial_deadline.is_some() && status.is_some_and(|map| map.content_window) &&
                        matches!(&result, Err(StreamError::SetupRejected { .. }));
                    if !allocated && rejected && late_map.retry_rejected(&desired, round) {
                        // No slot exists to tear down. Re-sample the live window after
                        // backoff, including when the original three seconds expire.
                        crate::emit_log(&format!("CLUSTER: projected type111 SETUP explicitly rejected show={} round={round}; retry once after 500ms", desired.show_revision));
                        continue;
                    }
                    // An uncertain outcome may still have allocated on the receiver.
                    // Never re-arm discovery while that allocation might be live.
                    let reserved = allocated || (result.is_err() && !rejected);
                    if reserved {
                        late_map.allocated(desired.show_revision, main_connection, round,
                            first_deadline.filter(|_| recovery_attempt && window_wait));
                    }
                    if recovery_attempt && (reserved || rejected || !window_wait) {
                        recovered_show = Some(desired.show_revision);
                    }
                    if let Err(e) = result {
                        // The failed stream belongs to this card. The receiver's showUI
                        // remains valid for a replacement card until it is explicitly revoked.
                        if !recovering && !receiver_retry && e.is_startup_retryable() && before_first_idr_deadline(first_deadline) &&
                            first_write_retry.is_none_or(|(retried, _)| retried != attempt) {
                            first_write_retry = Some((attempt, tokio::time::Instant::now() + Duration::from_millis(250)));
                            crate::emit_log(&format!("CLUSTER: type111 startup timed out; one retry after old stream cleanup: {}", e.detail()));
                        } else {
                            // A duplicate show while we were still sampling or
                            // awaiting SETUP is not permission to retry a failure.
                            failed_attempt = Some((attempt, e.retry_cutoff(started_at, retry_after_failure)));
                            crate::emit_log(&format!("CLUSTER: type111 stopped: {}", e.detail()));
                        }
                    }
                    if let Some(retired) = retired {
                        pending_cleanup = Some(Cleanup::new(retired, display_index, Some(round), desired.show_revision, card));
                        continue;
                    }
                }
            }
        }
        tokio::select! {
            _ = wait_for_instrument_session_end(&session) => return,
            changed = rx.changed() => if changed.is_err() { return; },
            reply = async {
                if let Some(setup) = pending_cleanup.as_ref()
                    .and_then(|cleanup| cleanup.stream.late_setup.as_ref()) {
                    if let Some(reply) = setup.wait_for_reply().await { return reply; }
                }
                std::future::pending().await
            } => late_setup_reply = Some(reply),
            _ = async {
                match map_context.as_mut() {
                    Some(context) if context.received.has_changed().is_ok() => { let _ = context.received.changed().await; }
                    _ => std::future::pending().await,
                }
            } => (),
            _ = tokio::time::sleep_until(retry_at.unwrap_or_else(|| tokio::time::Instant::now() + Duration::from_secs(1))),
                if pending_cleanup.is_some() || suggestion_target.is_some() || rx.borrow().has_live_grant() ||
                    (waiting_hcp3 && !probed) => (),
        }
    }
}

fn foreground_map_entry() -> i64 {
    let Some(bridge) = crate::TRANSCODER_BRIDGE.read().clone() else { return 0; };
    crate::with_env(|env| env.call_method(bridge.as_obj(), "clusterMapForegroundEntry", "()J", &[])?.j()).unwrap_or(0)
}

async fn report_foreground_map<S: MapSource>(session: Arc<ScreenSession>, rx: watch::Receiver<Request>,
    foreground: impl Fn() -> i64 + Sync, interval: Duration, ack: Option<watch::Sender<Option<ForegroundMapAck>>>) {
    let body = bplist::encode(&Value::dict(vec![("type", Value::str("changeUIContext")),
        ("params", Value::dict(vec![("url", Value::str("maps:"))]))]));
    let mut reported = None;
    let mut retried_before_write = None;
    loop {
        tokio::time::sleep(interval).await;
        if rx.has_changed().is_err() || !session.session_is_live() { return; }
        let entry = foreground();
        if entry <= 0 { continue; }
        let Some(connection) = current_main_connection(&session) else { continue; };
        let context = (entry, connection);
        if reported == Some(context) { continue; }
        let selection = {
            let current = rx.borrow();
            if current.selection != 0 && !current.has_live_grant() { continue; }
            current.selection
        };
        // Bind to a known route when possible. The accepted map context is still
        // useful when the route source temporarily has no generation to report.
        let route = (selection == 0 && ack.is_some()).then(S::projected_route).flatten().flatten();
        let started = AtomicBool::new(false);
        let check = |write: &mut dyn FnMut() -> io::Result<usize>| {
            if rx.borrow().selection != selection { return None; }
            with_current_main(&session, connection, || {
                let current = rx.borrow();
                if current.selection != selection || foreground() != entry { return None; }
                let result = write();
                if result.as_ref().is_ok_and(|count| *count > 0) { started.store(true, Ordering::Release); }
                Some(result)
            })
        };
        let result = session.control.request_plist_while("POST", "/command", &body, Duration::from_secs(2), Some(&check)).await;
        match result {
            Ok(reply) => {
                let status = crate::resource_trace::validate_ack("MAP_CONTEXT", &reply);
                crate::emit_log(&format!("CLUSTER: RTSP#{} changeUIContext maps: CSeq={:?} RTSP={} ack={status:?}",
                    session.control.trace_id(), reply.cseq(), reply.status()));
                if let (Ok(()), 0, Some(ack)) = (status, selection, &ack) {
                    ack.send_replace(Some(ForegroundMapAck { entry, connection, route }));
                }
            }
            Err(crate::rtsp::RequestError::Withdrawn) => continue,
            Err(error) => {
                let written = started.load(Ordering::Acquire);
                crate::emit_log(&format!("CLUSTER: RTSP#{} changeUIContext maps: started={written} {error}", session.control.trace_id()));
                if !written && retried_before_write != Some(context) && !session.control.is_closed() {
                    retried_before_write = Some(context);
                    continue;
                }
            }
        }
        // A rejection or uncertain delivery must not repeat on the same connection and page.
        reported = Some(context);
    }
}

async fn suggest_ui(session: &ScreenSession, urls: &[String], check: crate::rtsp::CheckedWrite<'_>,
    idle_selection: Option<watch::Receiver<Request>>) -> (bool, Option<i32>) {
    let body = bplist::encode(&Value::dict(vec![
        ("type", Value::str("suggestUI")),
        ("params", Value::dict(vec![("urls", Value::array(urls.iter().map(|url| Value::str(url)).collect()))])),
    ]));
    let started = AtomicBool::new(false);
    let track_write = |write: &mut dyn FnMut() -> io::Result<usize>| check(&mut || {
        let result = write();
        if result.as_ref().is_ok_and(|count| *count > 0) { started.store(true, Ordering::Release); }
        result
    });
    let post = session.control.post_map_suggestion(&body, &track_write);
    let result = if let Some(mut selection) = idle_selection {
        // A repeat hint can wait for the control writer as long as the IC's entire
        // first-frame window. Leave the worker's own watch cursor untouched.
        tokio::pin!(post);
        tokio::select! {
            result = &mut post => result,
            _ = wait_for_instrument_session_end(session) => return (false, None),
            _ = async {
                let _ = selection.wait_for(|r| r.has_live_grant() || r.selection != 0).await;
            } => {
                // Once a prefix reached the wire we must finish the RTSP message.
                if !started.load(Ordering::Acquire) { return (false, None); }
                post.await
            }
        }
    } else { post.await };
    match result {
        Ok(None) => (false, None),
        Ok(Some(cseq)) => {
            let urls: Vec<_> = urls.iter().map(|url| diagnostic_map_url(url)).collect();
            crate::emit_log(&format!("CLUSTER: map suggestion written RTSP#{} CSeq={cseq} urls={urls:?}; waiting for receiver showUI",
                session.control.trace_id()));
            (true, Some(cseq))
        }
        Err(error) => {
            crate::emit_log(&format!("CLUSTER: map suggestion write failed: {error}"));
            (started.load(Ordering::Acquire), None)
        }
    }
}

pub(crate) fn active_main_connection(session: &ScreenSession, grant: &AtomicBool) -> Option<u64> {
    if !grant.load(Ordering::Acquire) { return None; }
    current_main_connection(session).filter(|_| grant.load(Ordering::Acquire))
}

// A busy main sender is not a revoked connection. Let Tokio replace the waiting
// worker so event/control reads can still run while we obtain a consistent snapshot.
fn main_snapshot<T, R>(lock: &parking_lot::Mutex<T>, read: impl FnOnce(&T) -> R) -> R {
    if let Some(guard) = lock.try_lock() { return read(&guard); }
    if tokio::runtime::Handle::try_current().is_ok_and(|rt|
        rt.runtime_flavor() == tokio::runtime::RuntimeFlavor::MultiThread) {
        tokio::task::block_in_place(|| read(&lock.lock()))
    } else {
        read(&lock.lock())
    }
}

fn current_main_connection(session: &ScreenSession) -> Option<u64> {
    if !session.owned.load(Ordering::Acquire) || !session.session_is_live() {
        return None;
    }
    // Release the pipeline lock before inspecting the same modes lock used by the pump's install path.
    let main = main_snapshot(&session.params.pipeline, |p| p.main_video_connection.clone())?;
    if let Some((modes, revision)) = main.resource_grant {
        if !main_snapshot(&modes, |m| m.owns_main_transport(revision)) { return None; }
    }
    Some(main.id)
}

fn bmw_map_session(session: &ScreenSession) -> bool {
    let params = &session.params;
    matches!(params.head_unit_profile.as_str(), "bmw_id6" | "bmw_id85" | "bmw_id9") &&
        !params.desktop_receiver && !params.skip_bluetooth_handoff && !session.software_receiver
}

// A selected BMW IC has its own showUI lifetime even across a main Take.
// SETUP and every frame write still require the live main transport.
#[derive(Clone)]
struct InstrumentMainLease {
    modes: Arc<parking_lot::Mutex<crate::modes::Modes>>,
    permanent: u64,
    revision: u64,
}

impl InstrumentMainLease {
    fn capture(session: &ScreenSession, connection: u64) -> Option<Self> {
        let (modes, revision) = main_snapshot(&session.params.pipeline, |p| {
            p.main_video_connection.as_ref().filter(|m| m.id == connection)?.resource_grant.clone()
        })?;
        let permanent = main_snapshot(&modes, |m| m.phone_screen_lease())?;
        Some(Self { modes, permanent, revision })
    }

    // None retires the stream. Some(None) waits for the replacement sender.
    // A missing socket alone is not evidence of a receiver ownership change.
    fn after_main_change(&mut self, session: &ScreenSession, retain_take: bool) -> Option<Option<u64>> {
        let (permanent, revision, owned) = main_snapshot(&self.modes, |m|
            (m.phone_screen_lease(), m.main_transport_generation(), m.screen_owned()));
        if revision == self.revision || (!retain_take && permanent != Some(self.permanent)) { return None; }
        if !owned || !session.owned.load(Ordering::Acquire) { return Some(None); }
        let Some(main) = main_snapshot(&session.params.pipeline, |p| p.main_video_connection.clone()) else {
            return Some(None);
        };
        let (modes, installed) = main.resource_grant?;
        if !Arc::ptr_eq(&modes, &self.modes) { return None; }
        if installed != revision { return Some(None); }
        self.permanent = permanent?;
        self.revision = revision;
        Some(Some(main.id))
    }
}

fn with_current_main(session: &ScreenSession, connection: u64,
    run: impl FnOnce() -> Option<io::Result<usize>>) -> Option<io::Result<usize>> {
    with_current_main_modes(session, connection, None, |_| run())
}

fn with_current_main_modes(session: &ScreenSession, connection: u64,
    navigation_modes: Option<&Arc<parking_lot::Mutex<crate::modes::Modes>>>,
    run: impl FnOnce(Option<&crate::modes::Modes>) -> Option<io::Result<usize>>) -> Option<io::Result<usize>> {
    // Never park a runtime worker with the RTSP writer reserved. Retry the
    // entire authorization check, including stopUI, before sending any bytes.
    let busy = || Some(Err(io::ErrorKind::ResourceBusy.into()));
    let main = {
        let Some(pipeline) = session.params.pipeline.try_lock() else { return busy(); };
        pipeline.main_video_connection.clone()?
    };
    if main.id != connection { return None; }
    // Match the main sender's mode -> pipeline lock order. Hold both only around try_write.
    let screen_modes = main.resource_grant.as_ref().map(|(modes, _)| modes);
    if screen_modes.zip(navigation_modes).is_some_and(|(a,b)| !Arc::ptr_eq(a,b)) { return None; }
    let modes = if let Some(modes) = screen_modes.or(navigation_modes) {
        let Some(guard) = modes.try_lock() else { return busy(); };
        Some(guard)
    } else { None };
    if let Some((_, revision)) = &main.resource_grant {
        if !modes.as_ref()?.owns_main_transport(*revision) { return None; }
    }
    let Some(pipeline) = session.params.pipeline.try_lock() else { return busy(); };
    if !session.owned.load(Ordering::Acquire) || pipeline.main_video_connection.as_ref()?.id != connection { return None; }
    session.shutdown.while_running(|| session.control.while_session_live(|| run(modes.as_deref())))??
}

enum StreamError {
    VideoWrite(io::Error),
    FirstIdrDeadline,
    SetupRejected { status: u16, received_at: Instant },
    Other(String),
}

impl StreamError {
    fn retry_cutoff(&self, started_at: Instant, after_failure: bool) -> Instant {
        if !after_failure { return started_at; }
        // A new show can follow a rejection in the same control read, before
        // the worker resumes. Only commands strictly after the reply qualify.
        match self {
            Self::SetupRejected { received_at, .. } => *received_at,
            _ => Instant::now(),
        }
    }

    fn is_first_write_timeout(&self) -> bool {
        matches!(self, Self::VideoWrite(error) if error.get_ref().is_some_and(|cause| cause.is::<InstrumentFirstWriteTimeout>()))
    }

    fn is_startup_retryable(&self) -> bool {
        matches!(self, Self::FirstIdrDeadline) || self.is_first_write_timeout()
    }

    fn detail(&self) -> String {
        match self {
            Self::VideoWrite(error) => error.to_string(),
            Self::FirstIdrDeadline => "no usable first IDR on the instrument TCP connection".into(),
            Self::SetupRejected { status, .. } => format!("SETUP status {status}"),
            Self::Other(error) => error.clone(),
        }
    }
}

impl From<String> for StreamError {
    fn from(error: String) -> Self { Self::Other(error) }
}

impl From<&str> for StreamError {
    fn from(error: &str) -> Self { Self::Other(error.to_owned()) }
}

async fn wait_for_next_map_frame(requests: &mut watch::Receiver<Request>, selected: impl Fn(&Request) -> bool,
    (options_revision, guidance): (u64, u64), round: u64, written_keyframe: u64, display: &Display, map_status: fn() -> MapStatus,
    expected_source: Option<(u64, u64)>, sampled_at: tokio::time::Instant) {
    let written = tokio::time::Instant::now();
    // Charge capture, encoding and the socket write to this IC frame. Never accumulate missed ticks.
    let start = if display.bmw_instrument { sampled_at } else { written };
    let next_update = start + Duration::from_nanos(1_000_000_000u64.div_ceil(display.encoder_fps as u64));
    // The IC's moving base map does not require a new maneuver or scene revision.
    let next_refresh = if display.bmw_instrument { next_update } else { written + Duration::from_secs(1) };
    loop {
        let layout_changed = {
            let current = requests.borrow_and_update();
            if !selected(&current) || current.keyframe != written_keyframe { return; }
            current.options_revision != options_revision
        };
        let now = tokio::time::Instant::now();
        if now >= next_refresh { return; }
        let wake_at = if now < next_update {
            next_update
        } else {
            let map = map_status();
            if layout_changed || map.guidance != guidance || map.ready_round() != Some(round) ||
                expected_source.is_some_and(|source| source != (map.card, map.scene)) { return; }
            (now + GUIDANCE_POLL).min(next_refresh)
        };
        tokio::select! {
            _ = tokio::time::sleep_until(wake_at) => {},
            change = requests.changed() => if change.is_err() { return; },
        }
    }
}

async fn wait_for_instrument_session_end(session: &ScreenSession) {
    tokio::select! {
        _ = session.shutdown.wait() => (),
        _ = session.control.wait_for_session_end() => (),
    }
}

async fn probe_instrument_first_frame<S: MapSource>(display: &Display, session: &ScreenSession,
    rx: &watch::Receiver<Request>, origin: ProbeOrigin, status: MapStatus,
    open_source: fn(&Display, u64, u64) -> Option<S>, map_status: fn() -> MapStatus,
    retired: &mut Option<ProbeRetirement>, setup_progress: &mut ProbeSetupProgress,
    retiring_sampler: &mut Option<tokio::task::JoinHandle<()>>,
    idle_probe: &mut Option<IdleProbe<S>>,
) -> Result<&'static str, String> {
    let shared = session.shared.as_ref().ok_or("pair-verify unavailable")?;
    let round = status.ready_round().ok_or("map not ready")?;
    let trace = session.control.trace_id();
    let main = origin.main;
    let hcp3 = rx.borrow().hcp3_receiver;
    let presentation = rx.borrow().presentation(display);
    let display = &Display { safe: presentation.safe, background: presentation.background, ..display.clone() };
    let [x, y, w, h] = display.safe;
    crate::emit_log(&format!("CLUSTER-PROBE: RTSP#{trace} canvas={}x{} safe=({x},{y},{w},{h}) background={:?} fps={}",
        display.width, display.height, presentation.background, display.encoder_fps));
    let display_for_source = display.clone();
    let cancelled = Arc::new(AtomicBool::new(false));
    let stop_sampling = cancelled.clone();
    let mut sample = tokio::task::spawn_blocking(move || {
        if stop_sampling.load(Ordering::Acquire) { return Err("probe sample cancelled"); }
        let source = open_source(&display_for_source, round, status.card).ok_or("instrument canvas encoder unavailable")?;
        if stop_sampling.load(Ordering::Acquire) { return Err("probe sample cancelled"); }
        if !source.set_presentation(presentation) {
            return Err("instrument map presentation unavailable");
        }
        let mut map = map_status();
        let sampled_at = Instant::now();
        let frame = source.sample(Sample::First(Default::default())).ok_or("probe encoder produced no first sample")?;
        map.guidance = source.sampled_guidance().unwrap_or(map.guidance);
        if !first_idr(&frame, &display_for_source) {
            let sps = crate::screen::annexb_nals(&frame).into_iter().find(|nal| crate::screen::nal_type(nal) == 7)
                .and_then(crate::h264::sps_dimensions);
            crate::emit_log(&format!("CLUSTER-PROBE: RTSP#{trace} first sample rejected canvas={}x{} sps={sps:?}",
                display_for_source.width, display_for_source.height));
            return Err("no matching SPS/PPS and IDR");
        }
        Ok((source, ProbeSample { frame, map, sampled_at, presentation }))
    });
    let mut selection = rx.clone();
    let selection_changed = |request: &Request| request.has_live_grant() || request.selection != origin.selection;
    let presentation_changed = |request: &Request| request.presentation(display) != presentation;
    let sample_result = tokio::select! {
        biased;
        _ = selection.wait_for(selection_changed) => {
            cancelled.store(true, Ordering::Release);
            sample.abort();
            // A started blocking task still owns its MediaCodec until its result is dropped.
            *retiring_sampler = Some(tokio::spawn(async move { drop(sample.await); }));
            return Ok("receiver selection changed before probe sample");
        }
        result = &mut sample => result,
    };
    {
        let current = rx.borrow();
        if !selection_changed(&current) && presentation_changed(&current) {
            *setup_progress = ProbeSetupProgress::PresentationSuperseded;
            return Ok("presentation changed during probe sample");
        }
    }
    let (source, mut initial_sample) = sample_result.map_err(|e| e.to_string())??;
    let source = Arc::new(source);
    // Save the lease before SETUP. The main sender can disappear while waiting
    // for its reply, even though showUI has already selected this probe.
    let lease = display.bmw_instrument.then(|| InstrumentMainLease::capture(session, main)).flatten();
    let conn = airplay::random_positive_i64();
    let slot = display.slot(conn, hcp3);
    let strict_setup = slot.strict;
    let stale_presentation = AtomicBool::new(false);
    let stale_age = AtomicBool::new(false);
    let check = |write: &mut dyn FnMut() -> io::Result<usize>, sample: &ProbeSample| {
        if selection_changed(&rx.borrow()) { return None; }
        with_current_main(session, main, || {
            let current = rx.borrow();
            if selection_changed(&current) { return None; }
            if current.presentation(display) != sample.presentation {
                stale_presentation.store(true, Ordering::Release);
                return None;
            }
            if !sample.same_map(map_status(), round) || !source.is_current() { return None; }
            let mut expired = false;
            let result = source.with_frame_write(round, sample.map.guidance, true, map_status, &mut || {
                if sample.expired() {
                    stale_age.store(true, Ordering::Release);
                    expired = true;
                    return Err(io::ErrorKind::WouldBlock.into());
                }
                write()
            });
            if expired { None } else { result }
        })
    };
    // After SETUP is written, showUI for this same probe can adopt the allocation.
    // Only a stop or a different selection cancels the wait for the receiver's reply.
    let selection_invalidates_allocation = |request: &Request| !origin.allocation_current(request);
    let mut refreshed = false;
    let (response, deferred) = loop {
        let sample_ms = initial_sample.sampled_at.elapsed().as_millis();
        let verify_at = Instant::now();
        if !initial_sample.expired() && !map_write_allowed(&source, rx, VERIFY_LIMIT, selection_changed).await {
            crate::emit_log(&format!("CLUSTER-PROBE: RTSP#{trace} preflight withdrawn card={} sample_ms={sample_ms} verify_ms={} selection_changed={}",
                status.card, verify_at.elapsed().as_millis(), selection_changed(&rx.borrow())));
            return Ok("probe source withdrawn before SETUP");
        }
        let verify_ms = verify_at.elapsed().as_millis();
        let deferred = session.control.deferred_reply();
        let wrote_setup = AtomicBool::new(false);
        let response = if initial_sample.expired() {
            stale_age.store(true, Ordering::Release);
            Ok(None)
        } else {
            let setup_check = |write: &mut dyn FnMut() -> io::Result<usize>| check(&mut || {
                let result = write();
                if result.as_ref().is_ok_and(|bytes| *bytes > 0) { wrote_setup.store(true, Ordering::Release); }
                result
            }, &initial_sample);
            crate::emit_log(&format!("CLUSTER-PROBE: RTSP#{trace} pre-showUI SETUP type111 uuid={} connection={conn} {}x{} sample_ms={sample_ms} verify_ms={verify_ms} refreshed={refreshed}",
                display.uuid, display.width, display.height));
            let invalidated = async { let _ = selection.wait_for(selection_invalidates_allocation).await; };
            tokio::pin!(invalidated);
            session.control.screen_setup_while(&stream_body(&display.uuid, Some(conn)), &setup_check,
                crate::rtsp::InstrumentSetupKind::Probe, &deferred, invalidated).await
        };
        if wrote_setup.load(Ordering::Acquire) {
            *setup_progress = ProbeSetupProgress::Written;
        }
        if !matches!(response, Ok(None)) || *setup_progress == ProbeSetupProgress::Written ||
            !stale_age.swap(false, Ordering::AcqRel) { break (response, deferred); }

        // A cold CarWith capture can consume the entire freshness budget. Retry
        // only an unwritten probe, once on the warm encoder, never the stale IDR.
        let map = map_status();
        let (still_pending, same_presentation) = {
            let current = rx.borrow();
            (!selection_changed(&current), !presentation_changed(&current))
        };
        if still_pending && !same_presentation {
            *setup_progress = ProbeSetupProgress::PresentationSuperseded;
            return Ok("presentation changed before probe refresh");
        }
        let retry = !refreshed && display.bmw_instrument && bmw_map_session(session) && still_pending && source.carwith_amap() &&
            current_main_connection(session) == Some(main) && map.ready_round() == Some(round) &&
            map.card == status.card && source.is_current();
        crate::emit_log(&format!("CLUSTER-PROBE: RTSP#{trace} expired before SETUP card={} sample_ms={sample_ms} verify_ms={verify_ms} age_ms={} retry_live_idr={retry}",
            status.card, initial_sample.sampled_at.elapsed().as_millis()));
        if !retry { return Ok("probe sample expired before SETUP"); }
        refreshed = true;
        let sampler = source.clone();
        let mut refresh = tokio::task::spawn_blocking(move || {
            let sampled_at = Instant::now();
            let frame = sampler.sample(Sample::Next(true, 0))?;
            let map = MapStatus { guidance: sampler.sampled_guidance().unwrap_or(map.guidance), ..map };
            Some(ProbeSample { frame, map, sampled_at, presentation })
        });
        initial_sample = tokio::select! {
            biased;
            _ = selection.wait_for(selection_changed) => {
                refresh.abort();
                *retiring_sampler = Some(tokio::spawn(async move { drop(refresh.await); }));
                return Ok("selection changed while refreshing probe IDR");
            }
            result = &mut refresh => result.map_err(|e| e.to_string())?.ok_or("probe refresh missed")?,
        };
        if !first_idr(&initial_sample.frame, display) { return Ok("probe refresh missing matching SPS/PPS or IDR"); }
        if presentation_changed(&rx.borrow()) {
            *setup_progress = ProbeSetupProgress::PresentationSuperseded;
            return Ok("presentation changed during probe refresh");
        }
    };
    let response = match response {
        Ok(Some(response)) => response,
        Ok(None) => {
            if *setup_progress == ProbeSetupProgress::NotWritten && stale_presentation.load(Ordering::Acquire) {
                *setup_progress = ProbeSetupProgress::PresentationSuperseded;
                return Ok("presentation changed before the first probe SETUP byte");
            }
            if selection_changed(&rx.borrow()) { return Ok("selection changed before SETUP"); }
            if current_main_connection(session) != Some(main) { return Ok("main changed before probe SETUP"); }
            if !initial_sample.same_map(map_status(), round) { return Ok("map or guidance changed before probe SETUP"); }
            if !source.is_current() { return Ok("card retired before probe SETUP"); }
            return Ok("probe SETUP write authority withdrawn");
        }
        Err(error) => {
            if matches!(error, crate::rtsp::RequestError::ReplyDeferred | crate::rtsp::RequestError::ReplyTimeout(_)) {
                *retired = Some(ProbeRetirement { stream: RetiredStream::pending(strict_setup, conn, Some(deferred), false),
                    wrote_idr: false, served_show: None });
            }
            if matches!(error, crate::rtsp::RequestError::ReplyDeferred) {
                return Ok("receiver selection changed while SETUP reply was pending");
            }
            return Err(error.to_string());
        }
    };
    if response.status() != 200 && (!strict_setup || explicit_setup_rejection(&response)) {
        return Err(format!("SETUP status {}", response.status()));
    }
    let retirement = retired.insert(ProbeRetirement { stream: RetiredStream::pending(strict_setup, conn, None, false),
        wrote_idr: false, served_show: None });
    if response.status() != 200 { return Err(format!("SETUP status {}", response.status())); }
    crate::resource_trace::validate_ack("CLUSTER_PROBE_SETUP", &response)?;
    let body = bplist::parse_rtsp(&response.body).map_err(|e| e.to_string())?;
    let port = response_port(&body, slot)?;
    retirement.stream.unconfirmed_setup = false;
    {
        let current = rx.borrow();
        if selection_invalidates_allocation(&current) {
            return Ok("receiver changed selection during SETUP");
        }
    }
    let current_map = map_status();
    if !current_map.active || current_map.round != round {
        return Ok("main stream or map source changed during SETUP");
    }
    if current_main_connection(session) != Some(main) &&
        !(bmw_map_session(session) && session.session_is_live() &&
            lease.clone().and_then(|mut saved| saved.after_main_change(session, true)).is_some() &&
            origin.accepts_grant(&rx.borrow())) {
        return Ok("main changed without a selected BMW probe during SETUP");
    }
    let show_deadline = tokio::time::Instant::from_std(response.received_at + SHOW_UI_WAIT_AFTER_SETUP);
    let factory = session.factory.clone();
    let host = session.params.car_ip.clone();
    // A queued blocking task can outlive the control session. A show for this
    // very probe may adopt it, but stop/show or reconnect must invalidate it.
    let dial = strict_setup
        .then(|| (session.control.clone(), session.shutdown.clone(), rx.clone()));
    let socket = tokio::task::spawn_blocking(move || {
        if let Some((control, shutdown, requests)) = dial {
            if shutdown.requested() || !control.session_is_live() || requests.has_changed().is_err() ||
                !origin.allocation_current(&requests.borrow()) { return None; }
        }
        factory.open_tcp(&host, port, 1500)
    }).await;
    // The matched grant could not use the allocation until its validated ACK.
    // Even an ACK just before the old deadline needs time for the first frame.
    let ack_window = |request: &Request| origin.first_idr_after_probe_work(request, display, response.received_at);
    {
        let current = rx.borrow();
        retirement.stream.recover_after_timeout = ack_window(&current).is_some() &&
            !before_first_idr_deadline(current.first_idr_deadline(display));
    }
    let socket = socket.map_err(|e| e.to_string())?.ok_or("connect type111 TCP failed")?;
    let (peer, writer) = socket.into_split();
    let mut sender = ScreenSender::new(writer, ScreenCipher::ChaCha(airplay::stream_key(shared, conn as u64)),
        display.width as u32, display.height as u32, false);
    sender.mark_instrument_probe(trace, conn);
    sender.set_instrument_connection(conn);
    let sender = retirement.stream.sender_until_teardown.insert(Box::new(sender));
    let mut selection = rx.clone();
    let selected = match tokio::time::timeout_at(show_deadline, selection.wait_for(selection_changed)).await {
        Ok(Ok(request)) => Some(request.clone()),
        Ok(Err(_)) => return Ok("session closed while awaiting showUI"),
        Err(_) => {
            let current = rx.borrow();
            selection_changed(&current).then(|| current.clone())
        }
    };
    let mut bound_card = status.card;
    let mut written_probe = None;
    let mut refresh_window = None;
    let request = if let Some(request) = selected {
        request
    } else {
        let refresh_until = tokio::time::Instant::now() + MAP_REBIND_WINDOW;
        let mut candidate = Some(initial_sample);
        while tokio::time::Instant::now() < refresh_until && !selection_changed(&rx.borrow()) {
            let present = rx.borrow().presentation(display);
            let map = map_status();
            if !map.active || map.round != round || current_main_connection(session) != Some(main) { break; }
            if map.ready && map.card != 0 && (map.card == bound_card || source.rebind_card(map.card)) {
                bound_card = map.card;
                let fresh = match candidate.take().filter(|sample| sample.matches(map, round) && sample.presentation == present) {
                    Some(sample) => Some(sample),
                    None => {
                        let sampler = source.clone();
                        let carwith_refresh = display.bmw_instrument && bmw_map_session(session) && source.carwith_amap();
                        let mut refresh = tokio::task::spawn_blocking(move || {
                            if !sampler.set_presentation(present) { return None; }
                            let sampled_at = Instant::now();
                            let frame = sampler.sample(Sample::Next(true, 0))?;
                            let map = MapStatus { guidance: sampler.sampled_guidance().unwrap_or(map.guidance), ..map };
                            Some(ProbeSample { frame, map, sampled_at, presentation: present })
                        });
                        let fresh = tokio::select! {
                            biased;
                            _ = selection.wait_for(selection_invalidates_allocation), if carwith_refresh || hcp3 => {
                                refresh.abort();
                                *retiring_sampler = Some(tokio::spawn(async move { drop(refresh.await); }));
                                return Ok("receiver withdrew allocated probe during resample");
                            }
                            result = &mut refresh => result.map_err(|error| error.to_string())?,
                        };
                        // A selected IC cannot use this encoder while capture is in
                        // progress. Only the matching show can inherit the socket.
                        let ready_at = Instant::now();
                        if carwith_refresh {
                            refresh_window = origin.first_idr_after_probe_work(&rx.borrow(), display, ready_at);
                        }
                        fresh
                    }
                };
                if selection_changed(&rx.borrow()) || tokio::time::Instant::now() >= refresh_until { break; }
                if let Some(sample) = fresh.filter(|sample| first_idr(&sample.frame, display)) {
                    let check_idr = |write: &mut dyn FnMut() -> io::Result<usize>| check(write, &sample);
                    let written = send_map_frame(&source, sender, &sample.frame, &check_idr, Duration::from_millis(500),
                        rx, selection_invalidates_allocation, None, false).await;
                    retirement.wrote_idr = match written {
                        Err(error) if error.get_ref().is_some_and(|cause| cause.is::<InstrumentFirstWriteTimeout>()) &&
                            selection_changed(&rx.borrow()) => false,
                        result => result.map_err(|error| error.to_string())?.written(),
                    };
                    if retirement.wrote_idr {
                        let completed_at = Instant::now();
                        #[cfg(test)]
                        let _ = rx.borrow().probe_written_at.set(completed_at);
                        written_probe = Some(WrittenProbeFrame { guidance: sample.map.guidance, scene: sample.map.scene,
                            completed_at, presentation: sample.presentation });
                        crate::emit_log(&format!("CLUSTER-PROBE: RTSP#{trace} showUI wait expired; first config and IDR written connection={conn} card={bound_card} bytes={}", sample.frame.len()));
                        break;
                    }
                }
            }
            tokio::select! {
                result = selection.wait_for(selection_changed) => if result.is_err() { return Ok("session closed while refreshing probe sample"); },
                _ = tokio::time::sleep(Duration::from_millis(40)) => (),
            }
        }
        let sent = retirement.wrote_idr;
        if sent {
            let _probe_feedback = written_probe.as_ref().and_then(|frame|
                InstrumentTarget::publish(&mut session.params.pipeline.lock(), trace, conn as u64,
                    &display.uuid, (bound_card, frame.scene), None));
            match tokio::time::timeout(PROBE_IDLE_AFTER, selection.wait_for(selection_changed)).await {
                Ok(Ok(request)) => request.clone(),
                Ok(Err(_)) => return Ok("session closed after IDR"),
                Err(_) => {
                    // The timeout and the control reader can wake in the same tick.
                    let current = rx.borrow();
                    if !selection_changed(&current) {
                        if !display.bmw_instrument && !hcp3 { return Ok("no receiver selection within 2s after IDR"); }
                        let ProbeRetirement { stream, wrote_idr, .. } = retired.take().ok_or("missing confirmed type111 probe")?;
                        *idle_probe = Some(IdleProbe { origin, wrote_idr, lease, round, card: bound_card, source, stream, peer });
                        if hcp3 { return Ok("HCP3 probe expired; checking selection at TEARDOWN write"); }
                        crate::emit_log(&format!("CLUSTER-PROBE: RTSP#{trace} no showUI after 2s; holding idle type111 connection={conn} sampling=paused"));
                        return Ok("waiting for BMW showUI on original socket");
                    }
                    current.clone()
                }
            }
        } else {
            let request = rx.borrow().clone();
            if !selection_changed(&request) {
                return Ok("no current IDR after waiting for showUI");
            }
            request
        }
    };
    if !request.has_live_grant() { return Ok("receiver stopped selection before or after probe IDR"); }
    let current_map = map_status();
    let grant = request.grant.as_ref().ok_or("missing instrument grant")?;
    // showUI can arrive during a borrow even before the two-second wait expires.
    if (retirement.wrote_idr || bmw_map_session(session)) && lease.is_some() && origin.accepts_grant(&request) &&
        active_main_connection(session, grant) != Some(main) {
        let ProbeRetirement { stream, wrote_idr, .. } = retired.take().ok_or("missing confirmed type111 probe")?;
        *idle_probe = Some(IdleProbe { origin, wrote_idr, lease, round, card: bound_card, source, stream, peer });
        return Ok("checking BMW main lease before resuming probe");
    }
    // A batched stop or display switch can be hidden by the latest watch value.
    if !origin.accepts_grant(&request) ||
        active_main_connection(session, grant) != Some(main) || !current_map.active || current_map.round != round {
        return Ok("receiver showUI cannot reuse probe: selection, main stream or map source changed");
    }
    // Keep the allocation and its cipher alive through the formal frame loop and its final TEARDOWN.
    let probe_written = retirement.wrote_idr;
    // The control reader can register showUI just after the socket completes the
    // probe write. Coalesce that handoff without delaying either path.
    let overlap = written_probe.filter(|frame|
        probe_handoff(frame.completed_at, request.grant_since));
    let delayed_first_deadline = refresh_window.or_else(|| ack_window(&request));
    let mut allocation = retired.take().map(|probe| probe.stream);
    let original_first_deadline = request.first_idr_deadline(display);
    let first_deadline = delayed_first_deadline.or(original_first_deadline);
    if delayed_first_deadline.is_some() {
        let cause = if refresh_window.is_some() { "showUI during resample" } else { "late SETUP confirmed" };
        crate::emit_log(&format!("CLUSTER-PROBE: RTSP#{trace} {cause}; using the same type111 first-frame window connection={conn} revision={}",
            request.show_revision));
    }
    crate::emit_log(&format!("CLUSTER-PROBE: RTSP#{trace} showUI revision={} reusing type111 connection={conn} canvas={}x{} fps={} map_round={round} card={} pre_show_idr={probe_written}",
        request.show_revision, display.width, display.height, display.encoder_fps, status.card));
    let result = stream(display, session, rx, grant, main, source, round,
        request.show_revision, StreamStart::Probe { card: bound_card, overlap, lease }, first_deadline,
        map_status, &mut allocation).await;
    *retired = allocation.map(|mut stream| {
        let served_show = request.first_idr_written.load(Ordering::Acquire).then_some(request.show_revision);
        let wrote_idr = probe_written || served_show.is_some();
        stream.recover_after_timeout = delayed_first_deadline.is_some() && !wrote_idr &&
            !before_first_idr_deadline(original_first_deadline);
        ProbeRetirement { stream, wrote_idr, served_show }
    });
    result.map_err(|error| error.detail().to_owned())?;
    Ok("reused type111 output ended")
}

struct ProbeSample {
    frame: Vec<u8>,
    map: MapStatus,
    sampled_at: Instant,
    presentation: Presentation,
}

impl ProbeSample {
    fn expired(&self) -> bool { self.sampled_at.elapsed() >= Duration::from_secs(1) }
    fn same_map(&self, map: MapStatus, round: u64) -> bool {
        map.ready_round() == Some(round) && (map.card, map.guidance, map.scene) ==
            (self.map.card, self.map.guidance, self.map.scene)
    }
    fn matches(&self, map: MapStatus, round: u64) -> bool { self.same_map(map, round) && !self.expired() }
}

fn probe_handoff(completed_at: Instant, grant_since: Option<Instant>) -> bool {
    grant_since.is_some_and(|at| at <= completed_at + PROBE_HANDOFF_GRACE)
}

#[derive(Clone, Copy)]
struct WrittenProbeFrame {
    guidance: u64,
    scene: u64,
    completed_at: Instant,
    presentation: Presentation,
}

enum StreamStart {
    Setup { first: MapFrame, binding: Option<(u64, u64)> },
    Probe { card: u64, overlap: Option<WrittenProbeFrame>, lease: Option<InstrumentMainLease> },
}

// A Shizuku transaction may stall. Run it before reserving the RTSP writer, main
// modes/pipeline or HUD read permit. The prefix guards still validate the exact
// binding and permission generation locally on every try_write, including retries.
const VERIFY_LIMIT: Duration = Duration::from_millis(300);
async fn map_write_allowed(source: &Arc<impl MapSource>, rx: &watch::Receiver<Request>,
    budget: Duration, withdrawn: impl Fn(&Request) -> bool) -> bool {
    let Some(gate) = source.verification_gate() else { return true; };
    let mut selection = rx.clone();
    let limit = budget.min(VERIFY_LIMIT);
    let started = Instant::now();
    // Dropping a JoinHandle cannot cancel JNI. The worker keeps the single permit
    // until it actually returns. No queued workers or authorizations shared across retries.
    let verify = async {
        let Ok(permit) = gate.clone().acquire_owned().await else { return false; };
        let source = Arc::downgrade(source);
        tokio::task::spawn_blocking(move || {
            let _permit = permit;
            // A queued check must not keep a retired encoder alive. A check
            // already in JNI owns only that encoder and its original permit.
            started.elapsed() < limit && source.upgrade().is_some_and(|source| source.verify_write())
        }).await.unwrap_or(false)
    };
    tokio::select! {
        biased;
        _ = selection.wait_for(withdrawn) => false,
        result = tokio::time::timeout(limit, verify) => result.unwrap_or(false) && started.elapsed() < limit,
    }
}

enum MapWrite { Unverified, Checked(bool) }

impl MapWrite {
    fn written(self) -> bool { matches!(self, Self::Checked(true)) }

    // Only a timeout before the first byte can be abandoned on a view change.
    // A failed tail leaves an incomplete record even if the map has recovered.
    fn clear_written(result: io::Result<Self>, current: bool) -> Result<bool, StreamError> {
        match result.map_err(StreamError::VideoWrite) {
            Ok(sent) => Ok(sent.written()),
            Err(error) if !current && error.is_first_write_timeout() => Ok(false),
            Err(error) => Err(error),
        }
    }
}

// At up to 30 FPS a normal 15s window contains at most 450 samples. Keep p95 bounded even
// during repeated permission checks. Only sort when emitting the summary.
#[derive(Default)]
struct MapStage {
    recent_us: Vec<u32>,
    count: u64,
    sum_us: u64,
    max_us: u32,
}

impl MapStage {
    const LIMIT: usize = 512;

    fn add(&mut self, elapsed: Duration) {
        let us = elapsed.as_micros().min(u32::MAX as u128) as u32;
        if self.recent_us.is_empty() { self.recent_us.reserve_exact(Self::LIMIT); }
        if self.recent_us.len() < Self::LIMIT { self.recent_us.push(us); }
        else { self.recent_us[self.count as usize % Self::LIMIT] = us; }
        self.count += 1;
        self.sum_us += u64::from(us);
        self.max_us = self.max_us.max(us);
    }

    fn report(&mut self) -> String {
        if self.count == 0 { return "-".into(); }
        self.recent_us.sort_unstable();
        let p95 = self.recent_us[(self.recent_us.len() * 95).div_ceil(100) - 1];
        let line = format!("{}/{}/{p95}/{}", self.count, self.sum_us / self.count, self.max_us);
        self.recent_us.clear();
        self.count = 0;
        self.sum_us = 0;
        self.max_us = 0;
        line
    }
}

#[derive(Default)]
struct MapPerformance {
    sample: MapStage,
    verify: MapStage,
    verifier_wait: Duration,
    tcp: MapStage,
    cadence: MapStage,
    missed: u64,
    unverified: u64,
    skipped: u64,
    errors: u64,
    last_source: Option<(u64, u64)>,
    mixed: bool,
}

impl MapPerformance {
    fn observe(&mut self, source: (u64, u64), result: &io::Result<MapWrite>, picture: Option<Duration>) {
        if self.last_source.replace(source).is_some_and(|old| old != source) { self.mixed = true; }
        match (result, picture) {
            (Ok(MapWrite::Checked(true)), Some(elapsed)) => self.tcp.add(elapsed),
            (Ok(MapWrite::Checked(_)), _) => self.skipped += 1,
            (Ok(MapWrite::Unverified), _) => self.unverified += 1,
            (Err(_), _) => self.errors += 1,
        }
    }

    fn report(&mut self, elapsed: Duration) -> String {
        let source = match self.last_source.take() {
            Some(_) if self.mixed => "source=mixed".into(),
            Some((card, scene)) => format!("card={card} scene={scene}"),
            None => "source=none".into(),
        };
        self.mixed = false;
        let fps = self.tcp.count as f64 / elapsed.as_secs_f64().max(0.001);
        let line = format!("{source} window_ms={} live_fps={fps:.2} n/mean/p95/max_us sample={} verify={} tcp_write={} cadence_wait={} missed={} unverified={} skipped={} write_errors={} verifier_wait_ms={}",
            elapsed.as_millis(), self.sample.report(), self.verify.report(), self.tcp.report(), self.cadence.report(),
            self.missed, self.unverified, self.skipped, self.errors, self.verifier_wait.as_millis());
        self.verifier_wait = Duration::ZERO;
        (self.missed, self.unverified, self.skipped, self.errors) = (0, 0, 0, 0);
        line
    }
}

async fn send_map_frame(source: &Arc<impl MapSource>, sender: &mut ScreenSender, frame: &[u8], check: crate::rtsp::CheckedWrite<'_>,
    budget: Duration, rx: &watch::Receiver<Request>, withdrawn: impl Fn(&Request) -> bool,
    verify: Option<&mut MapStage>, repeat_config: bool) -> io::Result<MapWrite> {
    let started = Instant::now();
    let allowed = map_write_allowed(source, rx, budget, &withdrawn).await;
    let elapsed = started.elapsed();
    if let Some(stage) = verify { stage.add(elapsed); }
    if !allowed { return Ok(MapWrite::Unverified); }
    let budget = budget.saturating_sub(elapsed);
    if budget.is_zero() { return Ok(MapWrite::Checked(false)); }
    let mut selection = rx.clone();
    let send = sender.send_instrument_map_while(frame, crate::timing::monotonic_nanos()/1000, check, budget, repeat_config);
    tokio::pin!(send);
    tokio::select! {
        biased;
        result = &mut send => return result.map(MapWrite::Checked),
        _ = selection.wait_for(withdrawn) => (),
    }
    // Finish a started record if the receiver still reads. A stopped receiver
    // may never drain it. Retire that socket without ever resuming its cipher.
    tokio::time::timeout(STOP_RECORD_DRAIN, send).await
        .map_err(|_| io::Error::new(io::ErrorKind::Interrupted, "type111 withdrawn during video write"))?
        .map(MapWrite::Checked)
}

async fn stream(display: &Display, session: &ScreenSession, rx: &watch::Receiver<Request>, grant: &Arc<AtomicBool>,
                main_connection: u64, encoder: Arc<impl MapSource>, round: u64, show_revision: u64,
                start: StreamStart, first_deadline: Option<Instant>, map_status: fn() -> MapStatus,
                pending_cleanup: &mut Option<RetiredStream>) -> Result<(),StreamError> {
    let selected = |current: &Request| current.show_revision == show_revision &&
        current.grant.as_ref().is_some_and(|active| Arc::ptr_eq(active, grant) && active.load(Ordering::Acquire));
    let withdrawn = |current: &Request| !selected(current);
    let (grant_since, first_idr_written, keyframe_baseline, delay_map_return, hcp3) = {
        let current = rx.borrow();
        if !selected(&current) { return Ok(()); }
        (current.grant_since, current.first_idr_written.clone(), current.keyframe_baseline,
            current.delay_map_return(display, session), current.hcp3_receiver)
    };
    let retain_take = display.bmw_instrument && bmw_map_session(session);
    let mut lease = match &start {
        StreamStart::Probe { lease: Some(saved), .. } if retain_take => Some(saved.clone()),
        _ => InstrumentMainLease::capture(session, main_connection),
    };
    let bound_main = AtomicU64::new(main_connection);
    let grant_current = || {
        let selected = selected(&rx.borrow());
        selected && active_main_connection(session, grant) == Some(bound_main.load(Ordering::Relaxed))
    };
    let authorized = || grant_current() && encoder.is_current();
    let (source_card, prepared_scene, overlap) = match &start {
        StreamStart::Probe { card, overlap, .. } => (Some(AtomicU64::new(*card)), None, *overlap),
        StreamStart::Setup { binding, .. } =>
            (binding.map(|(card, _)| AtomicU64::new(card)), binding.map(|(_, scene)| scene), None),
    };
    let map_ready = || {
        let map = map_status();
        map.ready_round() == Some(round) && source_card.as_ref().is_none_or(|card| card.load(Ordering::Acquire) == map.card)
    };
    let from_probe = matches!(&start, StreamStart::Probe { .. });
    let log_tag = if from_probe { "CLUSTER-PROBE" } else { "CLUSTER" };
    let can_park = |lease: &Option<InstrumentMainLease>| retain_take && session.session_is_live() &&
        lease.clone().and_then(|mut saved| saved.after_main_change(session, true)).is_some() &&
        selected(&rx.borrow()) && { let map = map_status(); map.active && map.round == round };
    if (!grant_current() && !(from_probe && can_park(&lease))) || (!from_probe && (!authorized() || !map_ready())) ||
        !before_first_idr_deadline(first_deadline) { return Ok(()); }
    // Once SETUP has been accepted, a card change within the same map round
    // belongs to the rebind loop. The first sample must still pass the card checks.
    let allocation_current = |deadline| {
        if !before_first_idr_deadline(deadline) { return false; }
        if source_card.is_none() { return authorized() && map_ready(); }
        let map = map_status();
        grant_current() && map.active && map.round == round
    };
    let source_current = |expected: Option<(u64, u64)>| {
        expected.is_none_or(|source| {
            let map = map_status();
            source == (map.card, map.scene)
        })
    };
    let check_frame = |write: &mut dyn FnMut() -> io::Result<usize>, frame: &MapFrame, require_ready: bool, deadline, source| {
        if !grant.load(Ordering::Acquire) { return None; }
        with_current_main(session, bound_main.load(Ordering::Relaxed), || {
            let current = rx.borrow();
            if !selected(&current) || current.options_revision != frame.options_revision || current.keyframe != frame.keyframe {
                return None;
            }
            if !source_current(source) { return None; }
            // Keep the age check next to the socket write, after the source and card checks.
            let mut expired = false;
            let result = encoder.with_frame_write(round, frame.guidance, require_ready, map_status, &mut || {
                if frame.expired() || !before_first_idr_deadline(deadline) {
                    expired = true;
                    return Err(io::ErrorKind::WouldBlock.into());
                }
                write()
            });
            if expired { None } else { result }
        })
    };
    let bmw_instrument = same_uuid(&display.uuid, BMW_IC_UUID);
    async {
        let mut return_setup_at = None;
        let mut return_not_before = None;
        let mut delivery_deadline = first_deadline;
        let (sender, first, connection) = match start {
            StreamStart::Probe { .. } => {
                let allocation = pending_cleanup.as_mut().ok_or("missing probe allocation")?;
                let sender = allocation.sender_until_teardown.as_deref_mut().ok_or("missing probe socket")?;
                sender.set_ownership(grant.clone());
                if overlap.is_none() && rx.borrow().id85_first_delivery(display, session) {
                    if let Some(age) = grant_since.zip(sender.instrument_config_at())
                        .and_then(|(show, config)| show.checked_duration_since(config))
                        .filter(|age| *age >= PROBE_IDLE_AFTER) {
                        sender.rearm_instrument_config();
                        crate::emit_log(&format!("CLUSTER-PROBE: RTSP#{} ID8.5 resume connection={} revision={show_revision} config_age_ms={} awaiting VideoConfig + live IDR",
                            session.control.trace_id(), allocation.connection, age.as_millis()));
                    }
                }
                (sender, None, allocation.connection)
            }
            StreamStart::Setup { first, .. } => {
                if !map_write_allowed(&encoder, rx, VERIFY_LIMIT, withdrawn).await { return Ok(()); }
                let shared = session.shared.as_ref().ok_or("pair-verify unavailable")?;
                let conn = airplay::random_positive_i64();
                crate::emit_log(&format!("CLUSTER: RTSP#{} active map and IDR ready, SETUP type111 connection={conn} canvas={}x{} fps={} safe={:?}",
                    session.control.trace_id(), display.width, display.height, display.encoder_fps, display.safe));
                let check = |write: &mut dyn FnMut() -> io::Result<usize>| {
                    if !grant.load(Ordering::Acquire) { return None; }
                    with_current_main(session, main_connection, || {
                        if !map_ready() { return None; }
                        let current = rx.borrow();
                        if !selected(&current) { return None; }
                        let mut expired = false;
                        let result = encoder.with_current_card(&mut || {
                            if !before_first_idr_deadline(first_deadline) {
                                expired = true;
                                return Err(io::ErrorKind::WouldBlock.into());
                            }
                            write()
                        });
                        if expired { None } else { result }
                    })
                };
                // An issued SETUP may allocate after the display's first-IDR window closes.
                // Keep its CSeq alive for the reply, then retire that exact allocation without dialing it.
                use crate::rtsp::{InstrumentSetupKind, RequestError};
                let kind = if bmw_instrument { InstrumentSetupKind::SelectedWithGrace } else { InstrumentSetupKind::Selected };
                let late_setup = session.control.deferred_reply();
                let slot = display.slot(conn, hcp3);
                let strict_setup = slot.strict;
                let mut selection = rx.clone();
                let stop_wait = async { let _ = selection.wait_for(withdrawn).await; };
                tokio::pin!(stop_wait);
                let setup_reply_deadline = Instant::now() + crate::rtsp::RtspChannel::SCREEN_SETUP_TIMEOUT;
                let response = match session.control.screen_setup_while(&stream_body(&display.uuid,Some(conn)), &check,
                    kind, &late_setup, stop_wait).await {
                    Ok(Some(response)) => response,
                    Ok(None) => return Ok(()),
                    Err(RequestError::ReplyDeferred) => {
                        *pending_cleanup = Some(RetiredStream::pending(strict_setup, conn, Some(late_setup), false));
                        return Ok(());
                    }
                    Err(error) => {
                        // After a reply timeout the receiver may have allocated the UUID anyway.
                        if matches!(error, crate::rtsp::RequestError::ReplyTimeout(_)) {
                            *pending_cleanup = Some(RetiredStream::pending(strict_setup, conn,
                                (bmw_instrument || strict_setup).then_some(late_setup), bmw_instrument));
                        }
                        return Err(error.to_string().into());
                    }
                };
                let status = response.status();
                if status != 200 {
                    // A timeout, server error, malformed reply or conflicting stream
                    // description is not proof that the receiver left the slot free.
                    if explicit_setup_rejection(&response) {
                        return Err(StreamError::SetupRejected { status, received_at: response.received_at });
                    }
                    if strict_setup {
                        *pending_cleanup = Some(RetiredStream::pending(strict_setup, conn, None, false));
                    }
                    return Err(format!("SETUP status {status}").into());
                }
                let setup_late = bmw_instrument && response.received_at >= setup_reply_deadline;
                let allocation = pending_cleanup.insert(RetiredStream::pending(strict_setup, conn, None, setup_late));
                if setup_late {
                    return Err("late type111 SETUP allocation".into());
                }
                let body = bplist::parse_rtsp(&response.body).map_err(|e|e.to_string())?;
                crate::resource_trace::validate_ack("CLUSTER_SETUP",&response)?;
                let port = response_port(&body, slot)?;
                allocation.unconfirmed_setup = false;
                let connect_deadline = if delay_map_return {
                    id85_delivery_deadline(first_deadline, response.received_at, response.received_at)
                } else { first_deadline };
                if !allocation_current(connect_deadline) &&
                    !(before_first_idr_deadline(connect_deadline) && can_park(&lease)) { return Ok(()); }
                let factory=session.factory.clone(); let host=session.params.car_ip.clone();
                let dial = strict_setup.then(|| (session.control.clone(), session.shutdown.clone(), grant.clone()));
                let socket=tokio::task::spawn_blocking(move || {
                    let remaining = connect_deadline.map_or(BMW_FIRST_IDR_WINDOW, |at| at.saturating_duration_since(Instant::now()));
                    if remaining.is_zero() { return None; }
                    if let Some((control, shutdown, grant)) = dial {
                        if shutdown.requested() || !control.session_is_live() || !grant.load(Ordering::Acquire) { return None; }
                    }
                    factory.open_tcp(&host, port, remaining.as_millis().clamp(1, 3000) as u32)
                }).await.map_err(|e|e.to_string())?;
                // The confirmed allocation owns the socket until selective TEARDOWN or session end.
                allocation.sender_until_teardown = socket.map(|socket| {
                    let (_, write) = socket.into_split();
                    let mut sender = ScreenSender::new(write, ScreenCipher::ChaCha(airplay::stream_key(shared, conn as u64)),
                        display.width as u32, display.height as u32, false);
                    sender.mark_instrument_map();
                    sender.set_instrument_connection(conn);
                    sender.set_ownership(grant.clone());
                    Box::new(sender)
                });
                if delay_map_return && allocation.sender_until_teardown.is_some() {
                    delivery_deadline = id85_delivery_deadline(first_deadline, response.received_at, Instant::now());
                }
                if !allocation_current(delivery_deadline) {
                    // A confirmed socket may finish connecting during a BMW Take.
                    // Only hand it to the lease check below, never write under the old grant.
                    if !retain_take || lease.is_none() || allocation.sender_until_teardown.is_none() ||
                        !session.session_is_live() || !selected(&rx.borrow()) { return Ok(()); }
                    let map = map_status();
                    if grant_current() || !map.active || map.round != round { return Ok(()); }
                }
                let sender = allocation.sender_until_teardown.as_deref_mut().ok_or("connect type111 TCP failed")?;
                if delay_map_return {
                    // Anchor the hold to SETUP 200. TCP connect time counts, and
                    // repeated showUI/options/keyframe requests never restart it.
                    // Discard the preflight IDR. Overlap a fresh capture with
                    // the tail of the hold, never the write or its final proof.
                    drop(first);
                    let (prepare_at, until) = id85_return_schedule(response.received_at, first_deadline);
                    let hold = until - response.received_at;
                    return_not_before = Some(until);
                    let mut changes = rx.clone();
                    let grace = delivery_deadline.zip(first_deadline)
                        .map_or(Duration::ZERO, |(end, original)| end.saturating_duration_since(original));
                    crate::emit_log(&format!("CLUSTER: RTSP#{} ID8.5 map return connection={conn} revision={show_revision} hold_after_setup_ms={} delivery_grace_ms={} awaiting live IDR",
                        session.control.trace_id(), hold.as_millis(), grace.as_millis()));
                    tokio::select! {
                        biased;
                        _ = wait_for_instrument_session_end(session) => return Ok(()),
                        _ = changes.wait_for(withdrawn) => return Ok(()),
                        _ = async {
                            if prepare_at > Instant::now() { tokio::time::sleep_until(prepare_at.into()).await; }
                        } => (),
                    }
                    return_setup_at = Some(response.received_at);
                    (sender, None, conn)
                } else {
                    (sender, Some(first), conn)
                }
            }
        };
        let mut first_idr_deadline = delivery_deadline.or_else(||
            (!bmw_instrument).then(|| Instant::now() + GENERIC_FIRST_IDR_WINDOW));
        // A later selection gets a fresh IDR. A selection at the probe boundary
        // may already have the right frame on this same socket.
        let mut sample = first;
        let mut first_written = false;
        let mut replay = if delay_map_return && rx.borrow().id85_replay_receiver {
            Id85ReturnReplay::AwaitingFirst
        } else { Id85ReturnReplay::Off };
        let mut loss = MapCaptureLoss::default();
        let mut last_progress = Instant::now();
        let mut performance = MapPerformance::default();
        let report = |performance: &mut MapPerformance, elapsed| {
            crate::media_log::offer(format!("CLUSTER-PERF: RTSP#{} type=111 streamConnectionID={connection} monoMs={} {}",
                session.control.trace_id(), crate::timing::monotonic_nanos() / 1_000_000, performance.report(elapsed)));
        };
        let mut expired_samples = 0u64;
        let mut written_keyframe = keyframe_baseline;
        let mut needs_idr = false;
        let mut idr_attempts = 0;
        let mut idr_revision = None;
        let mut last_written_options = None;
        let mut adopted_probe_view = None;
        let mut last_written_scene = None;
        // Feedback follows the visible map, not the longer-lived TCP allocation.
        let activation = grant_since.filter(|_| bmw_instrument && bmw_map_session(session) &&
            session.params.head_unit_profile == "bmw_id85")
            .map(|at| crate::video_feedback::InstrumentActivation::new(at, show_revision));
        let publish = |card, scene| InstrumentTarget::publish_timed(&mut session.params.pipeline.lock(),
            session.control.trace_id(), connection as u64, &display.uuid, (card, scene), Some(grant), activation.clone());
        let mut feedback = None;
        let mut rebind = MapRebindWait::default();
        let write_limit = Duration::from_millis(750);
        let mut write_wait = Duration::ZERO;
        let mut keyframe_requests = rx.clone();
        if let Some(frame) = overlap.filter(|_| grant_current()) {
            let map = map_status();
            let overlay_changed = {
                let current = rx.borrow();
                if selected(&current) &&
                    current.presentation(display) == frame.presentation &&
                    // The probe was freshness-checked at first write. A slow TCP
                    // drain does not invalidate the IDR just delivered to the instrument.
                    current.keyframe == keyframe_baseline &&
                    frame.completed_at.elapsed() < Duration::from_secs(1) &&
                    map.ready_round() == Some(round) && (map.guidance, map.scene) == (frame.guidance, frame.scene) &&
                    source_card.as_ref().is_some_and(|card| card.load(Ordering::Acquire) == map.card) && encoder.is_current() {
                    first_written = true;
                    replay.first_written(frame.completed_at);
                    adopted_probe_view = Some(frame.presentation);
                    last_written_options = Some(current.options_revision);
                    last_written_scene = Some(frame.scene);
                    first_idr_written.store(true, Ordering::Release);
                    current.map_options != Some(0)
                } else {
                    false
                }
            };
            if let Some(options_revision) = last_written_options {
                feedback = publish(map.card, frame.scene);
                crate::emit_log(&format!("CLUSTER-PROBE: RTSP#{} adopted in-flight IDR connection={connection} revision={show_revision}",
                    session.control.trace_id()));
                // The probe was sampled before SETUP and the showUI wait. Start the
                // live cadence at its write, unless the grant requires new overlays.
                if !overlay_changed {
                    wait_for_next_map_frame(&mut keyframe_requests, selected, (options_revision, frame.guidance), round,
                        written_keyframe, display, map_status, Some((map.card, frame.scene)), frame.completed_at.into()).await;
                }
            }
        }
        let mut parked_at: Option<Instant> = None;
        loop {
            if !grant_current() {
                if matches!(replay, Id85ReturnReplay::Waiting(_)) {
                    crate::emit_log(&format!("{log_tag}: ID8.5 map replay cancelled connection={connection} revision={show_revision} reason=grant_changed"));
                }
                replay = Id85ReturnReplay::Off;
                feedback.take();
                let reason = if !session.session_is_live() { Some("session_ended") }
                    else if !selected(&rx.borrow()) { Some("selection_withdrawn") }
                    else if !first_written && !retain_take && !before_first_idr_deadline(first_idr_deadline) { Some("first_idr_timeout") }
                    else if retain_take && { let m = map_status(); !m.active || m.round != round } { Some("map_round_changed") }
                    else { None };
                if let Some(reason) = reason {
                    crate::emit_log(&format!("{log_tag}: retire type111 connection={connection} revision={show_revision} reason={reason} parked={}", parked_at.is_some()));
                    break;
                }
                match lease.as_mut().and_then(|lease| lease.after_main_change(session, retain_take)) {
                    None => {
                        crate::emit_log(&format!("{log_tag}: retire type111 connection={connection} revision={show_revision} reason=main_lease_lost retain_take={retain_take}"));
                        break;
                    }
                    Some(None) => {
                        if parked_at.is_none() {
                            crate::emit_log(&format!("{log_tag}: main unavailable; holding type111 connection={connection} revision={show_revision} first_written={first_written} retain_take={retain_take}"));
                            parked_at = Some(Instant::now());
                            sample = None;
                        }
                        tokio::select! {
                            _ = wait_for_instrument_session_end(session) => break,
                            _ = keyframe_requests.wait_for(withdrawn) => {
                                crate::emit_log(&format!("{log_tag}: retire parked type111 connection={connection} revision={show_revision} reason=selection_withdrawn"));
                                break;
                            },
                            _ = tokio::time::sleep(Duration::from_millis(100)) => continue,
                        }
                    }
                    Some(Some(id)) => {
                        // Locks taken by after_main_change may span stopUI + a new show.
                        if !session.session_is_live() || withdrawn(&rx.borrow()) { break; }
                        bound_main.store(id, Ordering::Relaxed);
                        let waited = parked_at.take().map_or(Duration::ZERO, |time| time.elapsed());
                        let wait_ms = waited.as_millis();
                        last_progress += waited;
                        // A CarWith display may have been switching when the main
                        // transport stopped. Do not charge its binding budget for
                        // time we were forbidden to sample. Never extend a grant timeout.
                        if retain_take && rebind.carwith && !rebind.service {
                            rebind.since = rebind.since.map(|since| since + waited);
                        }
                        if retain_take && !first_written && first_idr_deadline.is_some() {
                            first_idr_deadline = Some(Instant::now() + BMW_FIRST_IDR_WINDOW);
                        }
                        sample = None;
                        needs_idr = true;
                        loss = MapCaptureLoss::default();
                        idr_attempts = 0;
                        crate::emit_log(&format!("{log_tag}: main returned; refreshing type111 connection={connection} main={id} revision={show_revision} wait_ms={wait_ms} requesting live IDR"));
                        continue;
                    }
                }
            }
            if last_progress.elapsed() >= Duration::from_secs(15) {
                report(&mut performance, last_progress.elapsed());
                crate::emit_log(&format!("{log_tag}: RTSP#{} type111 progress connection={connection} expired_samples={expired_samples} {}",
                    session.control.trace_id(), sender.diagnostics()));
                last_progress = Instant::now();
            }
            let deadline = if first_written { None } else { first_idr_deadline };
            if !before_first_idr_deadline(deadline) {
                crate::emit_log("CLUSTER: first IDR window expired; retiring type111 allocation");
                if !bmw_instrument { return Err(StreamError::FirstIdrDeadline); }
                break;
            }
            // Start the poll before reading JNI. A pre-deadline observation cannot
            // retire the stream merely because its return crossed the deadline.
            let observed_at = tokio::time::Instant::now();
            let map = map_status();
            if let Some(card) = &source_card {
                if !map.active || map.round != round { break; }
                let ready = map.ready_round() == Some(round) && map.card != 0;
                let missing = !ready || card.load(Ordering::Acquire) != map.card || !encoder.is_current();
                if missing && !rebind.carwith && map.recovery == MapRecovery::CarWithDisplay {
                    crate::emit_log(&format!("{log_tag}: CarWith display missing connection={connection} holding type111 budget_ms={}",
                        CARWITH_REBIND_WINDOW.as_millis()));
                }
                if (missing || rebind.until_live_frame()) && rebind.must_retire(observed_at, map) {
                    if !grant_current() { continue; }
                    crate::emit_log(&format!("{log_tag}: map source rebind timed out; retiring type111 allocation"));
                    break;
                }
                // A timed-out Binder check still owns the only verification slot.
                // Do not encode a replacement IDR or spend its verification budget
                // waiting behind the old call. Poll deadlines and main ownership
                // while blocked, and re-read the current card before drawing.
                if rebind.carwith {
                    if let Some(gate) = encoder.verification_gate().filter(|g| g.available_permits() == 0) {
                        let waiting = Instant::now();
                        let poll = tokio::time::Instant::now() + VERIFIER_POLL;
                        let wake = rebind.final_poll_end(map).map_or(poll, |end| poll.min(end));
                        tokio::select! {
                            biased;
                            _ = keyframe_requests.wait_for(withdrawn) => break,
                            _ = wait_for_instrument_session_end(session) => break,
                            permit = gate.acquire() => if permit.is_err() { break; },
                            _ = tokio::time::sleep_until(wake) => (),
                        }
                        performance.verifier_wait += waiting.elapsed();
                        continue;
                    }
                }
                if missing {
                    feedback.take();
                    if !grant_current() { continue; }
                    needs_idr = true;
                    sample = None;
                    if ready && encoder.rebind_card(map.card) {
                        if !grant_current() { continue; }
                        card.store(map.card, Ordering::Release);
                        crate::emit_log(&format!("{log_tag}: RTSP#{} reusing type111 connection={connection} rebound card={} awaiting IDR",
                            session.control.trace_id(), map.card));
                    } else {
                        tokio::select! {
                            _ = wait_for_instrument_session_end(session) => break,
                            _ = tokio::time::sleep(Duration::from_millis(40)) => {},
                            change = keyframe_requests.changed() => if change.is_err() { break; },
                        }
                        continue;
                    }
                }
                if rebind.since.is_some() {
                    let live = map_status();
                    if !grant_current() { continue; }
                    if !live.active || live.round != round { break; }
                    let now = tokio::time::Instant::now();
                    if rebind.until_live_frame() && rebind.must_retire(now, live) { break; }
                    if !encoder.is_current() || !live.ready || live.card != map.card { continue; }
                    if rebind.begin_final_check(now, live) {
                        if !encoder.carwith_amap() { break; }
                        crate::emit_log(&format!("{log_tag}: CarWith final window check connection={connection} card={} revision={show_revision}", live.card));
                        sample = None;
                        needs_idr = true;
                        loss = MapCaptureLoss::default();
                        idr_attempts = 0;
                    }
                    // Binding alone is not progress. A revoke before the first live
                    // frame must not buy another 20 seconds on this allocation.
                    if !rebind.until_live_frame() { rebind = MapRebindWait::default(); }
                    if missing || !rebind.until_live_frame() {
                        loss = MapCaptureLoss::default();
                        idr_attempts = 0;
                    }
                }
            } else if !authorized() || !map_ready() {
                if !grant_current() { continue; }
                break;
            }
            let (options, options_revision, next_key, presentation) = {
                let current = rx.borrow();
                let presentation = current.presentation(display);
                (current.map_options.unwrap_or_default(), current.options_revision, current.keyframe, presentation)
            };
            let guidance = map.guidance;
            let scene = map.scene;
            let frame_source = source_card.as_ref().map(|_| (map.card, scene));
            if feedback.as_ref().is_some_and(|target| target.source != (map.card, scene)) ||
                last_written_options != Some(options_revision) {
                feedback.take();
            }
            loss.select(map.card, scene, options_revision);
            let same_view = |request: &Request| selected(request) &&
                request.options_revision == options_revision && request.keyframe == next_key;
            if first_written && loss.since.is_some() && loss.due(Instant::now()) {
                // Clear encoding and the socket wait can each span a viewport change.
                // Never draw again with the old presentation after either wait. The
                // check under the write permit still decides the actual first byte.
                let clear_current = || {
                    if !same_view(&rx.borrow()) { return false; }
                    if !authorized() { return false; }
                    let live = map_status();
                    live.ready_round() == Some(round) && (live.card, live.scene) == (map.card, scene)
                };
                if !clear_current() { continue; }
                feedback.take();
                let source = encoder.clone();
                let sampled_at = Instant::now();
                let clear = tokio::task::spawn_blocking(move || source.sample(Sample::Clear(true))).await.ok().flatten();
                // A later live frame must be independent of the clear frame, even if it never reached the peer.
                needs_idr = true;
                sample = None;
                if !clear_current() { continue; }
                if let Some(bytes) = clear.filter(|frame| first_idr(frame, display)) {
                    let blank = MapFrame { bytes, options_revision, guidance, sampled_at, keyframe: next_key };
                    let check = |write: &mut dyn FnMut() -> io::Result<usize>| check_frame(write, &blank, true, None, frame_source);
                    let result = send_map_frame(&encoder, sender, &blank.bytes, &check, Duration::from_millis(500),
                        rx, withdrawn, None, false).await;
                    let current = clear_current();
                    // Account for the committed record on the old view before
                    // resampling. A forceKeyFrame alone must not clear it twice.
                    // A different card, scene or viewport resets loss on select.
                    loss.cleared = MapWrite::clear_written(result, current)?;
                    if !current { continue; }
                }
            }
            let render_revision = (options_revision, guidance, next_key);
            if idr_revision != Some(render_revision) {
                idr_revision = Some(render_revision);
                idr_attempts = 0;
            }
            if idr_attempts >= 3 {
                // A blank crop can recover without another guidance or keyframe request.
                // Before first write, only a bounded startup window permits another unsolicited burst.
                tokio::select! {
                    _ = tokio::time::sleep(Duration::from_millis(if first_written { 500 } else { 250 })) => (),
                    change = keyframe_requests.wait_for(|request| !same_view(request)), if first_written => {
                        if change.is_err() { break; }
                        continue;
                    },
                }
                if first_written || next_key != written_keyframe || deadline.is_some() { idr_attempts = 0; }
                continue;
            }
            let previous_scene = last_written_scene.or(prepared_scene.filter(|_| sample.is_some()));
            let scene_changed = source_card.is_some() && previous_scene != Some(scene);
            let needs_refresh = scene_changed || sample.as_ref().is_none_or(|frame| frame.keyframe != next_key ||
                !frame.is_current(options_revision, guidance));
            if needs_refresh {
                // Charge repeated attempts to the same sample only. A fresh IDR can have
                // exactly the same scene and guidance as a frame that expired before write.
                write_wait = Duration::ZERO;
                let source = encoder.clone();
                let sampled_at = Instant::now();
                // A replacement cannot depend on an access unit that never reached the decoder.
                // A second showUI may supply ETA/compass options after probe adoption
                // but before the first live frame. The decoder still has the same reference.
                let view_changed = last_written_options != Some(options_revision) &&
                    adopted_probe_view != Some(presentation);
                // Use the next normal capture after the delay. Neither an old
                // in-flight AU nor the black clear frame can satisfy replay.
                let repeat_config = replay.due(sampled_at);
                let options = if repeat_config { options | CHECK_ENCODED_IDR } else { options };
                needs_idr |= !first_written || sample.is_some() || scene_changed || view_changed || repeat_config;
                let sync = needs_idr || next_key != written_keyframe;
                let returning = delay_map_return && !first_written && !rebind.until_live_frame();
                let capture_grant = (returning || repeat_config).then(|| Arc::clone(grant));
                let mut drawing = tokio::task::spawn_blocking(move || {
                    if capture_grant.as_ref().is_some_and(|g| !g.load(Ordering::Acquire)) { return None; }
                    if !source.set_presentation(presentation) { return None; }
                    let bytes = source.sample(Sample::Next(sync, options))?;
                    let guidance = source.sampled_guidance().unwrap_or(guidance);
                    Some(MapFrame { bytes, options_revision, guidance, sampled_at, keyframe: next_key })
                });
                let drawn = match deadline.filter(|_| !bmw_instrument || returning) {
                    Some(at) if returning => {
                        // Pre-roll belongs to this show only. A running Binder call retains
                        // its encoder, never the socket or write authority of a later grant.
                        tokio::select! {
                            biased;
                            _ = keyframe_requests.wait_for(withdrawn) => { drawing.abort(); break; }
                            _ = wait_for_instrument_session_end(session) => { drawing.abort(); break; }
                            _ = tokio::time::sleep_until(at.into()) => {
                                drawing.abort();
                                crate::emit_log("CLUSTER: ID8.5 return capture exceeded first IDR deadline");
                                break;
                            }
                            result = &mut drawing => result,
                        }
                    }
                    Some(at) => match tokio::time::timeout_at(tokio::time::Instant::from_std(at), drawing).await {
                        Ok(result) => result,
                        Err(_) if authorized() && map_ready() => return Err(StreamError::FirstIdrDeadline),
                        Err(_) => break,
                    },
                    None if rebind.until_live_frame() => {
                        // Binder cannot be cancelled. Retire this encoder if a new show
                        // supersedes it. A window verified just before the cutoff may
                        // finish its already-started sample within its normal 1s lifetime.
                        let cutoff = rebind.since.unwrap() + if rebind.service {
                            MAP_SERVICE_RECOVERY + MAP_REBIND_WINDOW
                        } else { CARWITH_REBIND_WINDOW };
                        let finish = cutoff.max(tokio::time::Instant::now() + Duration::from_secs(1));
                        tokio::select! {
                            biased;
                            _ = keyframe_requests.wait_for(withdrawn) => break,
                            _ = wait_for_instrument_session_end(session) => break,
                            _ = tokio::time::sleep_until(finish) => break,
                            result = drawing => result,
                        }
                    }
                    None if repeat_config => {
                        // A blocked Android capture cannot be interrupted, but it
                        // must never delay stopUI or own the next grant's sender.
                        tokio::select! {
                            biased;
                            _ = keyframe_requests.wait_for(withdrawn) => { drawing.abort(); break; }
                            _ = wait_for_instrument_session_end(session) => { drawing.abort(); break; }
                            result = &mut drawing => result,
                        }
                    }
                    None => drawing.await,
                };
                sample = drawn.map_err(|e|e.to_string())?;
                if sync && sample.as_ref().is_some_and(|frame| !first_idr(&frame.bytes, display)) {
                    sample = None;
                }
                performance.sample.add(sampled_at.elapsed());
                if sample.is_none() { performance.missed += 1; }
            }
            if let Some(until) = return_not_before {
                if sample.is_some() && Instant::now() < until {
                    tokio::select! {
                        biased;
                        _ = keyframe_requests.wait_for(withdrawn) => break,
                        _ = wait_for_instrument_session_end(session) => break,
                        _ = tokio::time::sleep_until(until.into()) => (),
                    }
                    // Tokio's clock can be advanced independently of the wall
                    // clock. Never let an early wake bypass the transport hold.
                    if Instant::now() < until { continue; }
                    let live = map_status();
                    if !same_view(&rx.borrow()) || !authorized() || live.ready_round() != Some(round) ||
                        (live.card, live.scene) != (map.card, scene) ||
                        sample.as_ref().is_none_or(|f| !f.is_current(options_revision, live.guidance)) {
                        sample = None;
                        needs_idr = true;
                        continue;
                    }
                }
                if Instant::now() >= until { return_not_before = None; }
            }
            // Slow captures can repeatedly finish too late to write. Treat them like a missing
            // sample so the last route is cleared and recovery requires a fresh IDR.
            if sample.as_ref().is_some_and(MapFrame::expired) {
                expired_samples += 1;
                sample = None;
            }
            let Some(frame) = &sample else {
                if authorized() && map_ready() {
                    // A codec may acknowledge the sync request on a later draw.
                    // Bound retries for these exact settings while keeping the stream allocated.
                    needs_idr = true;
                    loss.since.get_or_insert_with(Instant::now);
                    idr_attempts += 1;
                    tokio::time::sleep(Duration::from_millis(40)).await;
                    continue;
                }
                // A valid showUI can outlive the old Android display binding.
                // Always return to the rebind loop for these sources, even if
                // the window changed between sampling and the readiness check.
                if source_card.is_some() { continue; }
                let missing = map_status();
                if first_written && authorized() && missing.round == round && missing.ready_round().is_none() {
                    feedback.take();
                    let source = encoder.clone();
                    let sampled_at = Instant::now();
                    let clear = tokio::task::spawn_blocking(move ||source.sample(Sample::Clear(false))).await.ok().flatten();
                    if let Some(bytes) = clear.filter(|frame| first_idr(frame, display)) {
                        let blank = MapFrame { bytes, options_revision, guidance: missing.guidance, sampled_at, keyframe: next_key };
                        let check_clear_frame = |write: &mut dyn FnMut() -> io::Result<usize>| check_frame(write, &blank, false, None, frame_source);
                        let result = send_map_frame(&encoder, sender, &blank.bytes, &check_clear_frame,
                            Duration::from_millis(500), rx, withdrawn, None, false).await;
                        let selected_view = same_view(&rx.borrow());
                        MapWrite::clear_written(result, selected_view && authorized() && !map_ready())?;
                    }
                }
                if authorized() && map_ready() {
                    needs_idr = true;
                    continue;
                }
                if !grant_current() { continue; }
                crate::emit_log("CLUSTER: map unavailable; closing auxiliary output");
                break;
            };
            if !before_first_idr_deadline(deadline) { continue; }
            let check_live_frame = |write: &mut dyn FnMut() -> io::Result<usize>| check_frame(write, frame, true, deadline, frame_source);
            let write_started = Instant::now();
            let remaining = write_limit.saturating_sub(write_wait);
            if remaining.is_zero() {
                return Err(StreamError::VideoWrite(io::Error::new(io::ErrorKind::TimedOut, InstrumentFirstWriteTimeout)));
            }
            let budget = deadline.map_or(remaining, |at| remaining.min(at.saturating_duration_since(Instant::now())));
            // A configuration-only access unit can complete without a picture.
            let before = sender.frames_sent();
            let repeat_config = replay.due(frame.sampled_at);
            let written = send_map_frame(&encoder, sender, &frame.bytes, &check_live_frame, budget, rx, withdrawn,
                Some(&mut performance.verify), repeat_config).await;
            let picture = (sender.frames_sent() != before).then(|| sender.instrument_tcp_elapsed());
            if !first_written && picture.is_some() {
                replay.first_written(Instant::now());
            }
            if repeat_config {
                if let Some(elapsed) = replay.config_written(write_started, sender.instrument_config_at()) {
                    crate::emit_log(&format!("{log_tag}: ID8.5 map replay connection={connection} revision={show_revision} card={} scene={scene} first_idr_to_config_ms={} live_idr_written={} receiver_display=unknown",
                        map.card, elapsed.as_millis(), picture.is_some()));
                }
            }
            performance.observe((map.card, scene), &written, picture);
            let unverified = matches!(&written, Ok(MapWrite::Unverified)) && source_card.is_some() && grant_current();
            let amap_missed = unverified && encoder.carwith_amap();
            if unverified && (amap_missed || encoder.content_window_required()) {
                // No bytes attempted. Never retry this image after a missing CarWith window
                // proof. Share the display-loss deadline until a fresh IDR reaches the peer.
                if !rebind.carwith {
                    crate::emit_log(&format!("{log_tag}: CarWith window unverified connection={connection} holding type111 for fresh IDR"));
                }
                rebind.window_missed(write_started.into(), first_written && amap_missed);
                sample = None;
                needs_idr = true;
                // A valid capture reached verification. A previous capture miss
                // must not inject a blank frame or throttle this recovery.
                loss = MapCaptureLoss::default();
                idr_attempts = 0;
                let backoff = Duration::from_millis(40).saturating_sub(write_started.elapsed());
                if !backoff.is_zero() {
                    tokio::select! {
                        _ = keyframe_requests.wait_for(withdrawn) => break,
                        _ = tokio::time::sleep(backoff) => (),
                    }
                }
                continue;
            }
            write_wait += write_started.elapsed();
            let written = match written {
                Err(error) if error.get_ref().is_some_and(|cause| cause.is::<InstrumentFirstWriteTimeout>()) &&
                    (!before_first_idr_deadline(deadline) || !authorized() || !source_current(frame_source) ||
                        frame.keyframe != rx.borrow().keyframe ||
                        !frame.is_current(rx.borrow().options_revision, map_status().guidance)) => false,
                Err(error) => {
                    report(&mut performance, last_progress.elapsed());
                    return Err(StreamError::VideoWrite(error));
                }
                // A configuration or an empty access unit cannot restore the live
                // map or retire a failed capture. Never resubmit that same unit.
                Ok(MapWrite::Checked(true)) if picture.is_none() => {
                    sample = None;
                    needs_idr = true;
                    loss.since.get_or_insert_with(Instant::now);
                    idr_attempts += 1;
                    tokio::time::sleep(Duration::from_millis(40)).await;
                    continue;
                }
                Ok(result) => result.written(),
            };
            if !written {
                if frame.expired() {
                    expired_samples += 1;
                    loss.since.get_or_insert_with(Instant::now);
                    needs_idr = true;
                    sample = None;
                    continue;
                }
                if authorized() && map_ready() && source_current(frame_source) &&
                    frame.is_current(rx.borrow().options_revision, map_status().guidance) {
                    // A concurrent source publication can briefly hold the write permit.
                    tokio::time::sleep(Duration::from_millis(10)).await;
                }
                continue;
            }
            // The first byte was checked under the grant. A record already in
            // flight must drain even if a new view replaces it during the write.
            // Keep that completed frame out of the new view's feedback.
            if withdrawn(&rx.borrow()) { break; }
            if retain_take && !grant_current() {
                sample = None;
                needs_idr = true;
                continue;
            }
            if feedback.is_none() && rx.borrow().options_revision == frame.options_revision && source_current(frame_source) {
                feedback = publish(map.card, scene);
            }
            if !first_written {
                let elapsed = grant_since.map(|at| at.elapsed().as_millis());
                if let Some(at) = return_setup_at {
                    crate::emit_log(&format!("CLUSTER: RTSP#{} ID8.5 map return connection={connection} setup_to_live_idr_ms={} replay_armed={}",
                        session.control.trace_id(), at.elapsed().as_millis(), matches!(replay, Id85ReturnReplay::Waiting(_))));
                }
                let config_ms = grant_since.zip(sender.instrument_config_at()).map(|(show, config)|
                    if config >= show { (config - show).as_millis() as i64 } else { -((show - config).as_millis() as i64) });
                crate::emit_log(&format!("CLUSTER: first IDR written show_to_wire_ms={elapsed:?} show_to_config_ms={config_ms:?} connection={connection} revision={show_revision}"));
                let [x, y, w, h] = presentation.safe;
                let action = if from_probe { "continued " } else { "" };
                crate::emit_log(&format!("{log_tag}: RTSP#{} {action}type111 first IDR written connection={connection} revision={show_revision} canvas={}x{} safe=({x},{y},{w},{h}) background={:?}",
                    session.control.trace_id(), display.width, display.height, presentation.background));
                first_written = true;
                first_idr_written.store(true, Ordering::Release);
            }
            if frame.keyframe != written_keyframe && first_idr(&frame.bytes, display) {
                written_keyframe = frame.keyframe;
            }
            if needs_idr && last_written_scene.is_some() {
                crate::emit_log(&format!("{log_tag}: RTSP#{} refreshed type111 IDR connection={connection} canvas={}x{} card={} scene={scene} safe={:?} background={:?}",
                    session.control.trace_id(), display.width, display.height, map.card, presentation.safe, presentation.background));
            }
            if rebind.carwith {
                crate::emit_log(&format!("{log_tag}: CarWith live IDR restored connection={connection} card={} wait_ms={}",
                    map.card, rebind.since.unwrap().elapsed().as_millis()));
            }
            rebind = MapRebindWait::default();
            needs_idr = false;
            loss = MapCaptureLoss::default();
            idr_attempts = 0;
            adopted_probe_view = None;
            last_written_options = Some(frame.options_revision);
            last_written_scene = Some(scene);
            let wait_started = Instant::now();
            wait_for_next_map_frame(&mut keyframe_requests, selected, (frame.options_revision, frame.guidance), round, written_keyframe,
                display, map_status, frame_source, frame.sampled_at.into()).await;
            performance.cadence.add(wait_started.elapsed());
            sample = None;
        }
        Ok(())
    }.await
}

enum TeardownAck { Retired, AwaitSetup }

fn validate_teardown(reply: &crate::rtsp::RtspMessage, slot: InstrumentSlot<'_>,
    setup_unconfirmed: bool) -> Result<TeardownAck, String> {
    const NOT_FOUND: i64 = -6727;
    if slot.strict && !reply.first_line.starts_with("RTSP/") {
        return Err("non-RTSP type111 TEARDOWN response".into());
    }
    let mut identified = false;
    if !reply.body.is_empty() {
        let body = bplist::parse_rtsp(&reply.body).map_err(|_| "invalid type111 TEARDOWN body")?;
        if !slot.matches(&body) { return Err("type111 TEARDOWN result identifies another stream".into()); }
        identified = body.get("streamConnectionID").is_some();
        if let Some(streams) = body.get("streams") {
            let [entry] = streams.as_array().ok_or("invalid type111 TEARDOWN stream list")?.as_slice() else {
                return Err("ambiguous type111 TEARDOWN stream list".into());
            };
            if entry.get("type").and_then(Value::as_int) != Some(111) || !slot.matches(entry) {
                return Err("type111 TEARDOWN result identifies another stream".into());
            }
            identified |= entry.get("streamConnectionID").is_some();
            if let Some(status) = entry.get("status") {
                match status.as_int() {
                    Some(0) => (),
                    Some(NOT_FOUND) if !setup_unconfirmed && entry.get("uuid").is_some() && matches!(reply.status(), 200 | 404)
                        && body.get("status").is_none_or(|v| matches!(v.as_int(), Some(0 | NOT_FOUND))) => return Ok(TeardownAck::Retired),
                    _ => return Err(format!("type111 TEARDOWN rejected stream status={:?}", status.as_int())),
                }
            }
        }
    }
    crate::resource_trace::validate_ack("CLUSTER_TEARDOWN", reply)?;
    Ok(if setup_unconfirmed && !identified { TeardownAck::AwaitSetup } else { TeardownAck::Retired })
}

enum Hcp3Expiry { Recheck, Retired }

// Only an unselected, confirmed HCP3 probe can be rescued. The first positive
// write commits its retirement, even if showUI arrives before the RTSP ACK.
async fn expire_hcp3_probe(display: &Display, session: &ScreenSession, rx: &watch::Receiver<Request>,
    origin: ProbeOrigin, connection: i64) -> Result<Hcp3Expiry, String> {
    let started = AtomicBool::new(false);
    let check = |write: &mut dyn FnMut() -> io::Result<usize>| {
        session.shutdown.while_running(|| session.control.while_session_live(|| {
            // Keep the selection read guard through the nonblocking try_write.
            let request = rx.borrow();
            if origin.accepts_grant(&request) || rx.has_changed().is_err() { return None; }
            let result = write();
            if result.as_ref().is_ok_and(|n| *n > 0) { started.store(true, Ordering::Release); }
            Some(result)
        })).flatten().flatten()
    };
    let mut selection = rx.clone();
    let cancel = async {
        // Wake even while queued behind another control request. Once the
        // prefix is on the wire, keep waiting for this exact transaction.
        let _ = selection.wait_for(|r| origin.accepts_grant(r)).await;
        if started.load(Ordering::Acquire) { std::future::pending::<()>().await; }
    };
    let body = stream_body(&display.uuid, None);
    let result = session.control.screen_teardown_while(&body, &check, Some(cancel)).await;
    if !started.load(Ordering::Acquire) && (matches!(result, Ok(None)) || origin.accepts_grant(&rx.borrow())) {
        crate::emit_log(&format!("HCP3-CLUSTER: RTSP#{} TEARDOWN not written; rechecking selection connection={connection}",
            session.control.trace_id()));
        return Ok(Hcp3Expiry::Recheck);
    }
    let reply = result.map_err(|e| e.to_string())?.ok_or("HCP3 probe retirement withdrawn")?;
    match validate_teardown(&reply, display.slot(connection, true), false)? {
        TeardownAck::Retired => Ok(Hcp3Expiry::Retired),
        TeardownAck::AwaitSetup => Err("unconfirmed HCP3 probe retirement".into()),
    }
}

async fn release_stream(display: &Display, session: &ScreenSession, connection: i64, setup_unconfirmed: bool,
    cancel: Option<impl std::future::Future<Output = ()>>) -> Result<crate::rtsp::RtspMessage, String> {
    let check = |write: &mut dyn FnMut() -> io::Result<usize>| {
        session.shutdown.while_running(|| session.control.while_session_live(write)).flatten()
    };
    // Keep the UUID reserved. A timed-out SETUP needs affirmative proof about its
    // original allocation before a later SETUP can reuse this display.
    let body = stream_body(&display.uuid, setup_unconfirmed.then_some(connection));
    session.control.screen_teardown_while(&body, &check, cancel).await
        .map_err(|error| error.to_string())?.ok_or_else(|| "type111 control session is closing".into())
}

#[cfg(test)]
mod tests {
    use super::*;
    const MAIN: &str = "ab4f0144-bd7e-4bfe-8f81-76bc29117c57";
    const AUX: &str = "acabed80-3883-435c-9260-19128a4c1a79";
    const G68_MODEL: &str = "IDC23-G68-BMW-26-11";
    const G48_MODEL: &str = "IDC23-G48-BMW-26-11";
    const BMW_MAP_URL: &str = "maps:/car/instrumentcluster/map?showCompass=user&showETA=yes&showSpeedLimit=no";

    fn ready_map() -> MapStatus { MapStatus { round: 0, active: true, ready: true, card: 1, guidance: 1, scene: 0, recovery: MapRecovery::None, permission_revision: 1, content_window: false } }

    fn declared(d: Vec<Value>) -> Option<Display> {
        Display::declared(&Value::dict(vec![("displays",Value::array(d))]))
    }
    fn display(kind: i64, id: &str) -> Value {
        Value::dict(vec![("type",Value::int(kind)),("uuid",Value::str(id)),
            ("widthPixels",Value::int(1280)),("heightPixels",Value::int(720))])
    }
    fn idc23_panel(scale: i64, id: &str, w: i64, h: i64, view: [i64;4], safe: [i64;4]) -> Value {
        let rect = |[x,y,w,h]: [i64;4]| vec![("originXPixels",Value::int(x*scale)),("originYPixels",Value::int(y*scale)),
            ("widthPixels",Value::int(w*scale)),("heightPixels",Value::int(h*scale))];
        let mut area = rect(view);
        area.push(("safeArea",Value::dict(rect(safe))));
        Value::dict(vec![("type",Value::int(if id == MAIN {110} else {111})),("uuid",Value::str(id)),
            ("widthPixels",Value::int(w*scale)),("heightPixels",Value::int(h*scale)),
            ("viewAreas",Value::array(vec![Value::dict(area)]))])
    }

    fn untyped_panel(mut d: Value) -> Value {
        let Value::Dict(fields) = &mut d else { unreachable!() };
        fields.retain(|(key, _)| key.as_str() != Some("type"));
        d
    }

    #[test]
    fn mgu_cockpit_fullview_keeps_the_declared_safe_area_and_map_url_in_both_orders() {
        let full = [0, 0, 1632, 720];
        let panel = untyped_panel(idc23_panel(1, BMW_IC_UUID, 1632, 720, full, [536,110,560,500]));
        for main in [untyped_panel(display(110, MAIN)), display(110, MAIN), display(0, MAIN)] {
            for ic in 0..2 {
                let mut pair = vec![main.clone()];
                pair.insert(ic, panel.clone());
                let mut info = Value::dict(vec![
                    ("displays", Value::array(pair)),
                    ("altScreenSuggestUIURLs", Value::array(vec![Value::str(INSTRUMENT_ROOT)])),
                ]);
                let offer = Offer::prepare_with_sources(&info, true, false, true, false, |_| true, || true).unwrap();
                assert!(offer.advertises_bmw_urls(&info));
                assert!(offer.resolve(&info, &accepted_alt_screen()).is_none());
                assert_eq!(normalize_mgu_pair(&mut info), Ok(Some(ic)));
                assert_eq!(normalize_mgu_pair(&mut info), Ok(None));
                assert!(declares_display(&info, 111, BMW_IC_UUID));
                assert!(!bmw_initial_urls(&info).contains("IC.initialURL=display_absent"));
                let resolved = offer.resolve(&info, &accepted_alt_screen()).unwrap();
                assert_eq!(resolved.len(), 1);
                let d = &resolved[0];
                assert!(d.bmw_instrument);
                assert_eq!((d.width, d.height, d.safe), (1632, 720, [536,110,560,500]));
                assert_eq!(d.suggest_urls, [INSTRUMENT_ROOT]);
            }
        }
    }

    #[test]
    fn mgu_inference_rejects_ambiguous_identity_or_geometry_without_partial_changes() {
        let main = untyped_panel(display(110, MAIN));
        let ic = |safe| untyped_panel(idc23_panel(1, BMW_IC_UUID, 800, 480, [20,0,780,480], safe));
        let valid = ic([32,0,736,480]);
        let add = |mut d: Value, key: &str, v| {
            let Value::Dict(fields) = &mut d else { unreachable!() };
            fields.push((Value::str(key), v));
            d
        };
        let unchanged = |entries| {
            let mut info = Value::dict(vec![("displays", Value::array(entries))]);
            let before = info.clone();
            assert!(!matches!(normalize_mgu_pair(&mut info), Ok(Some(_))));
            assert_eq!(info, before);
        };
        for invalid in [
            untyped_panel(display(110, &BMW_IC_UUID.to_uppercase())), display(111, MAIN),
            untyped_panel(display(110, BMW_STAGE_UUID)), untyped_panel(display(110, "bad-id")),
            untyped_panel(display(110, "00000000-0000-0000-0000-000000000000")),
            add(main.clone(), "displayUUID", Value::str(AUX)),
            add(main.clone(), "uid", Value::str(BMW_IC_UUID)),
        ] { unchanged(vec![invalid, valid.clone()]); }
        let view = |d: &Value| d.get("viewAreas").unwrap().as_array().unwrap()[0].clone();
        let with_views = |views| add(add(untyped_panel(display(111, BMW_IC_UUID)),
            "viewAreas", Value::array(views)), "initialViewArea", Value::int(0));
        let mut missing_safe = view(&valid);
        let Value::Dict(fields) = &mut missing_safe else { unreachable!() };
        fields.retain(|(k,_)| k.as_str() != Some("safeArea"));
        let safe = view(&valid).get("safeArea").unwrap().clone();
        for invalid in [
            ic([19,0,720,480]), ic([20,-1,720,480]), ic([20,0,781,480]), ic([20,0,0,480]),
            with_views(vec![missing_safe.clone()]),
            with_views(vec![view(&valid), view(&ic([19,0,720,480]))]),
            with_views(vec![add(view(&valid), "displayUUID", Value::str(MAIN))]),
            with_views(vec![add(missing_safe.clone(), "safeArea", add(safe.clone(), "uid", Value::str(MAIN)))]),
            with_views(vec![add(missing_safe, "safeArea", add(safe, "originXPixels", Value::int(0)))]),
            untyped_panel(display(111, BMW_IC_UUID)), untyped_panel(display(111, AUX)),
            add(valid.clone(), "uid", Value::str(MAIN)),
            add(valid.clone(), "uuid", Value::str(BMW_IC_UUID)),
            add(valid.clone(), "initialViewArea", Value::int(1)),
            add(valid.clone(), "widthPixels", Value::int(800)),
            add(valid.clone(), "pixelWidth", Value::int(801)),
            add(valid.clone(), "type", Value::Null), add(valid.clone(), "type", Value::int(110)),
            add(valid.clone(), "UUID", Value::str(AUX)), display(111, BMW_IC_UUID),
        ] { unchanged(vec![main.clone(), invalid]); }
        unchanged(vec![valid.clone()]);
        unchanged(vec![main, valid, display(111, BMW_STAGE_UUID)]);
    }

    #[test]
    fn id9_inset_stage_only_identifies_the_verified_instrument_pair() {
        let model = G68_MODEL;
        let stage = "fc507e30-80a7-4fa4-9ff0-de15941b6641";
        let main = idc23_panel(1, MAIN, 2880, 960, [0,0,2880,840], [10,4,2860,836]);
        let instrument = |safe| idc23_panel(1, AUX, 2240, 896, [0,0,2240,896], safe);
        let panel = |id: &str, safe| idc23_panel(1, id, 2880, 960, [894,84,1922,716], safe);
        let ic = instrument([814,188,612,526]);
        let safe = [896,84,1918,716];
        let resolve = |name: &str, screens| {
            let info = Value::dict(vec![("model", Value::str(name)), ("manufacturer", Value::str("BMW")),
                ("displays", Value::array(screens)), ("altScreenSuggestUIURLs",
                    Value::array(vec![Value::str(INSTRUMENT_ROOT), Value::str(MAP_URL)]))]);
            Offer::AwaitingDisplays.resolve_with_diagnostics(&info, &accepted_alt_screen(), true, |_| {}).unwrap_or_default()
        };
        let screens = [main.clone(), ic.clone(), panel(stage, safe)];
        let fixed = idc23_panel(1, BMW_IC_UUID, 2240, 896, [0,0,2240,896], [814,188,612,526]);
        let valid = resolve(model, vec![panel(stage, safe), main.clone(), fixed]);
        assert_eq!(valid.len(), 1);
        assert_eq!(valid[0].uuid, BMW_IC_UUID);
        let fixed_stage = panel(BMW_STAGE_UUID, safe);
        let chosen = resolve(G48_MODEL, vec![fixed_stage.clone(), ic.clone(), main.clone()]);
        assert_eq!(chosen.len(), 1);
        assert!(chosen[0].bmw_instrument);
        assert_eq!(chosen[0].uuid, AUX);
        let minimal = Value::dict(vec![("type", Value::int(111)), ("uuid", Value::str(BMW_STAGE_UUID))]);
        for only_stage in [fixed_stage, panel(stage, safe), minimal] {
            for entries in [vec![only_stage.clone()], vec![main.clone(), only_stage.clone()]] {
                let partial = Value::dict(vec![("displays", Value::array(entries))]);
                let offer = Offer::prepare_with_sources(&partial, true, false, false, true, |_| false, || true).unwrap();
                assert!(matches!(&offer, Offer::Id9Stage(id) if *id == display_uuid(&only_stage).unwrap()));
                assert!(offer.resolve_with_diagnostics(&partial, &accepted_alt_screen(), true, |_| {}).is_none());
                assert!(Offer::prepare_with_sources(&partial, true, false, false, true, |_| false, || false).is_none());
                assert!(Offer::prepare_with_sources(&partial, true, false, false, false, |_| false, || true).is_none());
                assert!(Offer::prepare_with_sources(&partial, false, false, false, true, |_| true, || true).is_none());
            }
        }
        for name in [G68_MODEL, G48_MODEL, "IDC23-F78-BMW-26-11", "new-model"] {
            for order in [[0,1,2], [0,2,1], [1,0,2], [1,2,0], [2,0,1], [2,1,0]] {
                let chosen = resolve(name, order.map(|i: usize| screens[i].clone()).to_vec());
                assert_eq!(chosen.len(), 1);
                assert_eq!(chosen[0].uuid, AUX);
                assert_eq!(chosen[0].safe, [814,188,612,526]);
                assert!(chosen[0].bmw_instrument && chosen[0].initial_map.is_none());
                assert_eq!(chosen[0].suggest_urls, [INSTRUMENT_ROOT, MAP_URL]);
            }
            let info = Value::dict(vec![("model", Value::str(name)), ("displays", Value::array(screens.to_vec()))]);
            let generic = Offer::AwaitingDisplays.resolve(&info, &accepted_alt_screen()).unwrap();
            assert_eq!(generic.len(), 2);
            assert!(generic.iter().all(|d| !d.bmw_instrument));
        }
        let info = Value::dict(vec![("displays", Value::array(screens.to_vec()))]);
        let chosen = Offer::AwaitingDisplays.resolve_with_diagnostics(&info, &accepted_alt_screen(), true, |_| {}).unwrap();
        assert_eq!(chosen.len(), 1);
        assert_eq!(chosen[0].uuid, AUX);
        let mut zero_main = untyped_panel(main.clone());
        let Value::Dict(fields) = &mut zero_main else { unreachable!() };
        fields.push((Value::str("type"), Value::int(0)));
        let zero = resolve(G48_MODEL, vec![ic.clone(), panel(stage, safe), zero_main.clone()]);
        assert_eq!(zero.len(), 1);
        assert_eq!(zero[0].uuid, AUX);
        assert!(zero[0].bmw_instrument);
        assert!(resolve(G48_MODEL, vec![untyped_panel(main.clone()), ic.clone(), panel(stage, safe)]).is_empty());
        assert!(resolve(G48_MODEL, vec![main.clone(), ic.clone(), panel(stage, safe), zero_main.clone()]).is_empty());
        let plain = panel(stage, [894,84,1922,716]);
        let regular = resolve(G48_MODEL, vec![ic.clone(), plain, zero_main]);
        assert_eq!(regular.len(), 1);
        assert_eq!(regular[0].uuid, AUX);
        assert!(regular.iter().all(|d| !d.bmw_instrument && d.suggest_urls.is_empty()));
        let conflict = Value::dict(vec![("manufacturer", Value::str("other")), ("displays", Value::array(screens.to_vec()))]);
        assert!(Offer::AwaitingDisplays.resolve_with_diagnostics(&conflict, &accepted_alt_screen(), true, |_| {}).is_none());
        assert!(resolve(model, vec![main.clone(), panel(stage, safe)]).is_empty());
        for other in [panel(BMW_IC_UUID, safe), panel(AUX, safe), panel(&AUX.to_uppercase(), safe)] {
            assert!(resolve(model, vec![ic.clone(), main.clone(), other.clone()]).is_empty());
            assert!(resolve(model, vec![other, main.clone(), ic.clone()]).is_empty());
        }
        for (name, map, other) in [
            (model, instrument([815,188,612,526]), panel(stage, safe)),
            (model, ic.clone(), idc23_panel(1, stage, 2880, 960, [895,84,1922,716], [896,84,1918,716])),
            (model, ic, panel(stage, [895,84,1918,716])),
        ] {
            let unresolved = resolve(name, vec![main.clone(), other, map]);
            assert_eq!(unresolved.len(), 1);
            assert_eq!(unresolved[0].uuid, AUX);
            assert!(!unresolved[0].bmw_instrument && unresolved[0].suggest_urls.is_empty());
        }
    }

    #[test]
    fn id9_stage_is_never_a_map_target_even_when_another_view_is_initial() {
        let stage_id = "fc507e30-80a7-4fa4-9ff0-de15941b6641";
        let main = idc23_panel(1, MAIN, 2880, 960, [0,0,2880,840], [10,4,2860,836]);
        let ic = idc23_panel(1, AUX, 2240, 896, [0,0,2240,896], [814,188,612,526]);
        let full = [0,0,2880,960];
        let other = idc23_panel(1, stage_id, 2880, 960, full, full);
        let view = other.get("viewAreas").unwrap().as_array().unwrap()[0].clone();
        let info = |entries| Value::dict(vec![("displays", Value::array(entries)),
            ("altScreenSuggestUIURLs", Value::array(vec![Value::str(MAP_URL)]))]);
        for initial in [0, 1] {
            let mut stage = idc23_panel(1, stage_id, 2880, 960, [894,84,1922,716], [896,84,1918,716]);
            let Value::Dict(fields) = &mut stage else { unreachable!() };
            let Value::Array(views) = &mut fields.iter_mut().find(|(k,_)| k.as_str()==Some("viewAreas")).unwrap().1
                else { unreachable!() };
            views.insert(0, view.clone());
            fields.push((Value::str("initialViewArea"), Value::int(initial)));
            let partial = info(vec![stage.clone(), main.clone()]);
            let offer = Offer::prepare_with_sources(&partial, true, false, false, true, |_| false, || true).unwrap();
            assert!(offer.resolve_with_diagnostics(&partial, &accepted_alt_screen(), true, |_| {}).is_none());
            let complete = info(vec![ic.clone(), main.clone(), stage]);
            let chosen = offer.resolve_with_diagnostics(&complete, &accepted_alt_screen(), true, |_| {}).unwrap();
            assert_eq!(chosen.len(), 1);
            assert_eq!(chosen[0].uuid, AUX);
            assert!(chosen[0].suggest_urls.is_empty() && !chosen[0].bmw_instrument);
        }
    }

    #[test]
    fn id9_partial_stage_can_only_be_superseded_by_a_distinct_instrument() {
        let stage_id = "fc507e30-80a7-4fa4-9ff0-de15941b6641";
        let main = idc23_panel(1, MAIN, 2880, 960, [0,0,2880,840], [10,4,2860,836]);
        let ic = |id: &str| idc23_panel(1, id, 2240, 896, [0,0,2240,896], [814,188,612,526]);
        let stage = |id: &str| idc23_panel(1, id, 2880, 960, [894,84,1922,716], [896,84,1918,716]);
        for model in [G48_MODEL, G68_MODEL] {
            let info = |screens| Value::dict(vec![("model", Value::str(model)), ("displays", Value::array(screens))]);
            let early = info(vec![stage(stage_id)]);
            let offer = Offer::prepare_with_sources(&early, true, false, false, true, |_| false, || true).unwrap();
            let panels = [main.clone(), stage(stage_id), ic(AUX)];
            for order in [[0,1,2], [0,2,1], [1,0,2], [1,2,0], [2,0,1], [2,1,0]] {
                let complete = info(order.map(|i: usize| panels[i].clone()).to_vec());
                assert!(offer.resolve_with_diagnostics(&complete, &Value::dict(vec![]), true, |_| {}).is_none());
                let chosen = offer.resolve_with_diagnostics(&complete, &accepted_alt_screen(), true, |_| {}).unwrap();
                assert_eq!(chosen.len(), 1);
                assert!(chosen[0].bmw_instrument && chosen[0].id9_dual_panel);
                assert_eq!(chosen[0].uuid, AUX);
            }
            for screens in [
                vec![main.clone(), ic(&stage_id.to_uppercase())],
                vec![ic(stage_id), main.clone(), stage(AUX)],
                vec![main.clone(), ic(AUX), ic(BMW_IC_UUID)],
                vec![main.clone(), stage(stage_id), stage(BMW_STAGE_UUID)],
            ] {
                assert!(offer.resolve_with_diagnostics(&info(screens), &accepted_alt_screen(), true, |_| {}).is_none());
            }
        }
    }

    #[test]
    fn id9_ordinary_2240_instrument_keeps_its_own_uuid_and_viewport() {
        let safe = [710,100,820,690];
        let main = display(110, MAIN);
        let early = Value::dict(vec![("displays", Value::array(vec![
            idc23_panel(1, "fc507e30-80a7-4fa4-9ff0-de15941b6641", 2880, 960, [894,84,1922,716], [896,84,1918,716])
        ]))]);
        let deferred = Offer::prepare_with_sources(&early, true, false, false, true, |_| false, || true).unwrap();
        for id in [BMW_IC_UUID, AUX] {
            let ic = idc23_panel(1, id, 2240, 896, [0,0,2240,896], safe);
            let info = Value::dict(vec![("model", Value::str(G48_MODEL)), ("displays", Value::array(vec![ic, main.clone()]))]);
            let offer = Offer::prepare_with_sources(&info, true, false, false, true, |_| true, || true).unwrap();
            let chosen = offer.resolve_with_diagnostics(&info, &accepted_alt_screen(), true, |_| {}).unwrap();
            assert_eq!(chosen.len(), 1);
            assert_eq!(chosen[0].uuid, id);
            assert_eq!(chosen[0].safe, [710,100,820,690]);
            assert_eq!(chosen[0].bmw_instrument, id == BMW_IC_UUID);
            let after_stage = deferred.resolve_with_diagnostics(&info, &accepted_alt_screen(), true, |_| {}).unwrap();
            assert_eq!(after_stage.len(), 1);
            assert_eq!(after_stage[0].uuid, id);
            assert_eq!(after_stage[0].safe, [710,100,820,690]);
            let plain = [894,84,1922,716];
            let pair = Value::dict(vec![("model", Value::str("IDC23-F78-BMW-26-11")), ("displays", Value::array(vec![
                idc23_panel(1, MAIN, 2880, 960, [0,0,2880,840], [10,4,2860,836]),
                idc23_panel(1, id, 2240, 896, [0,0,2240,896], safe),
                idc23_panel(1, "fc507e30-80a7-4fa4-9ff0-de15941b6641", 2880, 960, plain, plain),
            ]))]);
            let offer = Offer::prepare_with_sources(&pair, true, false, false, true, |_| true, || true).unwrap();
            let chosen = offer.resolve_with_diagnostics(&pair, &accepted_alt_screen(), true, |_| {}).unwrap();
            assert_eq!(chosen.len(), 1);
            assert!(chosen[0].bmw_instrument);
            assert_eq!(chosen[0].uuid, id);
            assert_eq!(chosen[0].safe, [710,100,820,690]);
        }
    }

    #[test]
    fn id9_duplicate_identity_never_falls_through_to_generic_display_selection() {
        let stage_id = "fc507e30-80a7-4fa4-9ff0-de15941b6641";
        let screens = Value::array(vec![
            idc23_panel(1, MAIN, 2880, 960, [0,0,2880,840], [10,4,2860,836]),
            idc23_panel(1, AUX, 2240, 896, [0,0,2240,896], [814,188,612,526]),
            idc23_panel(1, stage_id, 2880, 960, [894,84,1922,716], [896,84,1918,716]),
        ]);
        let single = Value::array(vec![display(110, MAIN), display(111, AUX)]);
        for lists in [[single.clone(), screens.clone()], [screens.clone(), single]] {
            let info = Value::dict(lists.into_iter().map(|list| ("displays", list)).collect());
            assert!(Offer::AwaitingDisplays.resolve_with_diagnostics(&info, &accepted_alt_screen(), true, |_| {}).is_none());
        }
        for (key, value, reason) in [
            ("model", G68_MODEL, "ambiguous_model"),
            ("model", "IDC23-F78-BMW-26-11", "ambiguous_model"),
            ("manufacturer", "BMW", "ambiguous_manufacturer"),
            ("manufacturer", "other", "ambiguous_manufacturer"),
        ] {
            for reverse in [false, true] {
                let mut fields = vec![("model", Value::str(G68_MODEL)), ("manufacturer", Value::str("BMW")),
                    (key, Value::str(value)), ("displays", screens.clone())];
                if reverse { fields.reverse(); }
                let info = Value::dict(fields);
                let mut log = Vec::new();
                assert!(Offer::AwaitingDisplays.resolve_with_diagnostics(&info, &accepted_alt_screen(), true,
                    |line| log.push(line)).is_none());
                assert_eq!(log.last(), Some(&format!("rejected=id9_{reason}")));
            }
        }
    }

    #[test]
    fn id9_extra_screen_cannot_claim_a_negotiated_uuid_via_a_conflicting_alias() {
        let stage = "fc507e30-80a7-4fa4-9ff0-de15941b6641";
        for key in ["uid", "UUID", "displayUUID"] {
            for id in [MAIN, AUX, stage] {
                let mut screens = vec![
                    Value::dict(vec![("type", Value::int(112)), ("uuid", Value::str("897283c4-e67d-4f49-b141-66651720c266")),
                        (key, Value::str(&id.to_uppercase()))]),
                    idc23_panel(1, MAIN, 2880, 960, [0,0,2880,840], [10,4,2860,836]),
                    idc23_panel(1, AUX, 2240, 896, [0,0,2240,896], [814,188,612,526]),
                    idc23_panel(1, stage, 2880, 960, [894,84,1922,716], [896,84,1918,716]),
                ];
                for _ in 0..2 {
                    let info = Value::dict(vec![("displays", Value::array(screens.clone()))]);
                    assert!(Offer::AwaitingDisplays.resolve_with_diagnostics(&info, &accepted_alt_screen(), true, |_| {}).is_none());
                    screens.reverse();
                }
            }
        }
    }

    #[test]
    fn id9_early_ic_selection_survives_stage_traffic_until_the_instrument_is_confirmed() {
        let stage = "fc507e30-80a7-4fa4-9ff0-de15941b6641";
        let panel = Display { id9_dual_panel: true, ..aux() };
        for stop in [false, true] {
            let ingress = Arc::new(Ingress::default());
            ingress.track_pending_id9_selections();
            let start = Instant::now();
            let at = |n| start + Duration::from_millis(n);
            let show = command(AUX, MAP_URL);
            ingress.queue("showUI", &show, at(1), || true);
            if stop {
                ingress.queue("stopUI", &command(AUX, ""), at(3), || true);
                ingress.queue("showUI", &show, at(2), || true);
            }
            for n in 4..=72 {
                if n == 40 { ingress.configure_views(std::slice::from_ref(&panel)); }
                ingress.queue("showUI", &command(stage, MAP_URL), at(n), || true);
            }
            let rx = ingress.attach(AUX.into(), start, Request::default());
            assert_eq!(rx.borrow().has_live_grant(), !stop);
            assert_eq!(rx.borrow().last_selection.unwrap().stop_ui, stop);
            if stop {
                assert_ne!(rx.borrow().selection, 0, "a displaced stop still vetoes the startup probe");
                ingress.queue("showUI", &show, at(73), || true);
            }
            let commands = Commands { ids: vec![AUX.into(), stage.into()], ingress: Some(ingress) };
            let mixed = Value::dict(vec![("uuid", Value::str(AUX)), ("params", Value::dict(vec![
                ("uuid", Value::str(AUX)), ("displayUUID", Value::str(stage)),
            ]))]);
            assert!(commands.dispatch("forceKeyFrame", &mixed, at(74)));
            assert_eq!(rx.borrow().keyframe, 0);
            assert!(rx.borrow().stream_retry_request.is_none());
            assert!(commands.dispatch("forceKeyFrame", &show, at(75)));
            assert_eq!(rx.borrow().keyframe, 1);
        }
    }

    #[test]
    fn strict_panels_reject_stale_or_conflicting_connection_echoes() {
        let panel = Display { id9_dual_panel: true, ..aux() };
        let hcp3 = aux();
        let slots = [panel.slot(73, false), hcp3.slot(73, true)];
        let row = Value::dict(vec![("type", Value::int(111)), ("uuid", Value::str(AUX)),
            ("streamConnectionID", Value::int(73)), ("dataPort", Value::int(4400))]);
        let rows = Value::array(vec![row.clone()]);
        let mut duplicate = row.clone();
        let Value::Dict(fields) = &mut duplicate else { unreachable!() };
        fields.push((Value::str("streamConnectionID"), Value::int(72)));
        let mut ack = crate::rtsp::parse_rtsp_messages(&mut b"RTSP/1.0 200 OK\r\n\r\n".to_vec()).unwrap().remove(0);
        for invalid in [
            Value::dict(vec![("streams", rows.clone()), ("streamConnectionID", Value::int(72))]),
            Value::dict(vec![("streams", rows.clone()), ("streams", rows.clone())]),
            Value::dict(vec![("streams", Value::array(vec![duplicate]))]),
            Value::dict(vec![("streams", rows.clone()), ("displayUUID", Value::str(BMW_STAGE_UUID))]),
        ] {
            ack.body = bplist::encode(&invalid);
            for slot in slots {
                assert!(response_port(&invalid, slot).is_err());
                assert!(!confirmed_setup(&ack, slot));
                assert!(validate_teardown(&ack, slot, true).is_err());
            }
        }
        for slot in slots {
            ack.body.clear();
            assert!(matches!(validate_teardown(&ack, slot, true), Ok(TeardownAck::AwaitSetup)));
            ack.body = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
                ("type", Value::int(111)), ("dataPort", Value::int(4400)),
            ])]))]));
            assert!(confirmed_setup(&ack, slot));
            assert!(matches!(validate_teardown(&ack, slot, true), Ok(TeardownAck::AwaitSetup)));
            ack.body = bplist::encode(&Value::dict(vec![("streams", rows.clone())]));
            assert!(confirmed_setup(&ack, slot));
            assert!(matches!(validate_teardown(&ack, slot, true), Ok(TeardownAck::Retired)));
        }
    }

    #[test]
    fn id9_view_aliases_are_checked_only_for_the_live_instrument() {
        let area = ViewSafeArea { safe: [0,0,640,360], background: [0,0,640,360] };
        let panel = Display { id9_dual_panel: true, view_areas: vec![Some(area)], ..aux() };
        let ingress = Ingress::default();
        ingress.configure_views(std::slice::from_ref(&panel));
        let now = Instant::now();
        let rx = ingress.attach(AUX.into(), now, Request::default());
        let update = |uuid: &str, uid: &str| Value::dict(vec![
            ("uuid", Value::str(uuid)), ("uid", Value::str(uid)), ("viewAreaIndex", Value::int(0)),
        ]);
        assert_eq!(ingress.update_area(&update(MAIN, "CarKit-Main"), now), None);
        assert_eq!(ingress.update_area(&update(AUX, BMW_STAGE_UUID), now + Duration::from_millis(1)), Some(false));
        assert_eq!(rx.borrow().presentation(&panel).safe, panel.safe);
        assert_eq!(ingress.update_area(&update(AUX, AUX), now), Some(true));
        assert_eq!(rx.borrow().presentation(&panel).safe, area.safe);
        ingress.disable();
        assert_eq!(ingress.update_area(&update(AUX, MAIN), now), None);
    }

    #[test]
    fn id9_stage_alias_cannot_grant_a_pending_or_live_show_or_confirm_an_ic_reply() {
        let panel = Display { id9_dual_panel: true, ..aux() };
        for alias in ["uuid", "UUID", "displayUUID", "uid"] {
            let ambiguous = Value::dict(vec![("params", Value::dict(vec![("uuid", Value::str(AUX)),
                (alias, Value::str(BMW_STAGE_UUID)), ("url", Value::str(MAP_URL))]))]);
            let ingress = Ingress::default();
            let now = Instant::now();
            ingress.queue("showUI", &ambiguous, now, || true);
            ingress.configure_views(std::slice::from_ref(&panel));
            let requests = ingress.attach(AUX.into(), now, Request::default());
            assert!(!requests.borrow().has_live_grant());
            ingress.queue("showUI", &ambiguous, now + Duration::from_millis(1), || true);
            assert!(!requests.borrow().has_live_grant());
            ingress.queue("showUI", &command(AUX, MAP_URL), now + Duration::from_millis(2), || true);
            assert!(requests.borrow().has_live_grant());
            let body = |id: &str| Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
                ("type", Value::int(111)), ("dataPort", Value::int(4400)), ("streamConnectionID", Value::int(123)),
                ("uuid", Value::str(AUX)), (alias, Value::str(id)),
            ])]))]);
            assert_eq!(response_port(&body(&AUX.to_uppercase()), panel.slot(123, false)), Ok(4400));
            assert!(response_port(&body(BMW_STAGE_UUID), panel.slot(123, false)).is_err());
            let mut ack = crate::rtsp::parse_rtsp_messages(&mut b"RTSP/1.0 200 OK\r\n\r\n".to_vec()).unwrap().remove(0);
            ack.body = bplist::encode(&body(BMW_STAGE_UUID));
            assert!(validate_teardown(&ack, panel.slot(123, false), false).is_err());
        }
        let no_uuid = Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("dataPort", Value::int(4400)),
        ])]))]);
        assert_eq!(response_port(&no_uuid, panel.slot(123, false)), Ok(4400));
    }

    #[tokio::test]
    async fn id9_reconnect_keeps_late_setup_and_swapped_panel_uuids_on_their_own_control() {
        use crate::rtsp::{InstrumentSetupKind, RequestError};
        use crate::screen_resource::tests::{Fixture, read, reply};
        use tokio::{net::TcpListener, time::timeout};
        async fn issue(control: &crate::rtsp::RtspChannel, panel: &Display, conn: i64) -> crate::rtsp::DeferredReply {
            let late = control.deferred_reply();
            let check = |write: &mut dyn FnMut() -> io::Result<usize>| Some(write());
            let cancel_after_write = std::future::ready(());
            tokio::pin!(cancel_after_write);
            let result = control.screen_setup_while(&stream_body(&panel.uuid, Some(conn)), &check,
                InstrumentSetupKind::Selected, &late, cancel_after_write).await;
            assert!(matches!(result, Err(RequestError::ReplyDeferred)));
            late
        }
        let previous = Display { id9_dual_panel: true, ..aux() };
        let current = Display { uuid: "fc507e30-80a7-4fa4-9ff0-de15941b6641".into(), ..previous.clone() };
        let mut old = Fixture::new(crate::modes::Modes::initial()).await;
        let a = old.session.control.cluster_ingress();
        a.configure_views(std::slice::from_ref(&previous));
        let old_rx = a.attach(previous.uuid.clone(), Instant::now(), Request::default());
        a.queue("showUI", &command(AUX, MAP_URL), Instant::now(), || true);
        assert!(old_rx.borrow().has_live_grant());
        let old_setup = issue(&old.session.control, &previous, 41).await;
        let first = read(&mut old.car).await;
        old.session.shutdown.request(false);

        let mut new = Fixture::new(crate::modes::Modes::initial()).await;
        let b = new.session.control.cluster_ingress();
        b.track_pending_id9_selections();
        let since = Instant::now();
        let show = command(&current.uuid, MAP_URL);
        b.queue("showUI", &show, since - Duration::from_millis(1), || true);
        b.queue("showUI", &command(AUX, MAP_URL), since, || true);
        b.configure_views(std::slice::from_ref(&current));
        let rx = b.attach(current.uuid.clone(), since, Request::default());
        assert!(!rx.borrow().has_live_grant());
        b.queue("showUI", &show, Instant::now(), || true);
        let grant = rx.borrow().grant.clone().unwrap();
        let new_setup = issue(&new.session.control, &current, 42).await;
        let second = read(&mut new.car).await;
        assert_eq!(first.cseq(), second.cseq());

        a.queue("stopUI", &command(&current.uuid, ""), Instant::now(), || true);
        a.disable();
        assert!(!old_rx.borrow().has_live_grant());
        let video = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let limit = Duration::from_secs(2);
        reply(&mut old.car, &first, 200, &instrument_allocation(AUX, 41, &video)).await;
        let late = timeout(limit, old_setup.wait_for_reply()).await.unwrap().unwrap();
        assert!(confirmed_setup(&late, previous.slot(41, false)));
        assert!(!confirmed_setup(&late, current.slot(42, false)));
        drop(old_setup);
        assert!(new.session.control.has_pending_reply_for_test(second.cseq().unwrap()));
        reply(&mut new.car, &second, 200, &instrument_allocation(&current.uuid, 42, &video)).await;
        let confirmed = timeout(limit, new_setup.wait_for_reply()).await.unwrap().unwrap();
        assert!(confirmed_setup(&confirmed, current.slot(42, false)));
        assert!(grant.load(Ordering::Acquire) && Arc::ptr_eq(&grant, rx.borrow().grant.as_ref().unwrap()));
    }

    #[tokio::test]
    async fn id9_conflicting_roles_disable_early_and_late_show_ui() {
        use crate::screen_resource::tests::Fixture;
        let stage_id = "fc507e30-80a7-4fa4-9ff0-de15941b6641";
        let main = idc23_panel(1, MAIN, 2880, 960, [0,0,2880,840], [10,4,2860,836]);
        let instrument = |id: &str| idc23_panel(1, id, 2240, 896, [0,0,2240,896], [814,188,612,526]);
        let stage = |id: &str| idc23_panel(1, id, 2880, 960, [894,84,1922,716], [895,84,1920,716]);
        let mut conflicting = instrument(AUX);
        let Value::Dict(fields) = &mut conflicting else { unreachable!() };
        fields.push((Value::str("uid"), Value::str(stage_id)));
        let mut nested = instrument(AUX);
        let Value::Dict(fields) = &mut nested else { unreachable!() };
        let Value::Array(views) = &mut fields.iter_mut().find(|(k,_)| k.as_str()==Some("viewAreas")).unwrap().1
            else { unreachable!() };
        let Value::Dict(view) = &mut views[0] else { unreachable!() };
        let Value::Dict(safe) = &mut view.iter_mut().find(|(k,_)| k.as_str()==Some("safeArea")).unwrap().1
            else { unreachable!() };
        safe.push((Value::str("displayUUID"), Value::str(MAIN)));
        let mut ambiguous = stage(stage_id);
        let Value::Dict(fields) = &mut ambiguous else { unreachable!() };
        fields.push((Value::str("type"), Value::int(110)));
        let wrong_role = |alias| Value::dict(vec![("type", Value::int(112)), ("uuid", Value::str(stage_id)),
            (alias, Value::str(BMW_IC_UUID))]);
        for (map, other, requested) in [
            (untyped_panel(instrument(AUX)), stage(stage_id), stage_id),
            (idc23_panel(1, AUX, 2240, 896, [0,0,2240,896], [2200,188,612,526]), stage(stage_id), stage_id),
            (instrument(AUX), idc23_panel(1, stage_id, 2880, 960, [894,84,1922,716], [896,84,2000,716]), AUX),
            (instrument(BMW_IC_UUID), idc23_panel(1, BMW_STAGE_UUID, 2880, 960, [894,84,1922,716], [896,84,2000,716]), BMW_IC_UUID),
            (instrument(AUX), untyped_panel(stage(stage_id)), AUX),
            (instrument(AUX), ambiguous, AUX),
            (instrument(AUX), wrong_role("uid"), AUX),
            (instrument(AUX), wrong_role("displayUUID"), AUX),
            (instrument(AUX), stage(BMW_IC_UUID), BMW_IC_UUID),
            (instrument(BMW_STAGE_UUID), stage(stage_id), stage_id),
            (conflicting, stage(stage_id), AUX),
            (nested, stage(stage_id), AUX),
        ] {
            for reverse in [false, true] {
                let mut screens = vec![main.clone(), map.clone(), other.clone()];
                if reverse { screens.swap(1, 2); }
                let info = Value::dict(vec![("model", Value::str(if reverse { G48_MODEL } else { G68_MODEL })), ("displays", Value::array(screens)),
                    ("altScreenSuggestUIURLs", Value::array(vec![Value::str(MAP_URL)]))]);
                let mut f = Fixture::new(crate::modes::Modes::initial()).await;
                let session = Arc::get_mut(&mut f.session).unwrap();
                session.uuid = MAIN.into();
                session.params.head_unit_profile = "bmw_id9".into();
                session.params.id9_screen_bootstrap = true;
                let since = Instant::now();
                let ingress = f.session.control.cluster_ingress();
                ingress.queue("showUI", &command(requested, MAP_URL), Instant::now(), || true);
                let reply = accepted_alt_screen();
                for offer in [Offer::AwaitingDisplays, Offer::BmwInstrument] {
                    assert!(offer.resolve_with_diagnostics(&info, &reply, true, |_| {}).is_none());
                }
                // Replay the command against the actual authenticated selection.
                let early = Value::dict(vec![("displays", Value::array(vec![stage(stage_id)]))]);
                let offer = Offer::prepare_with_sources(&early, true, false, false, true, |_| true, || true).unwrap();
                if let Some(displays) = offer.resolve_with_diagnostics(&info, &reply, true, |_| {}) {
                    ingress.configure_views(&displays);
                    f.session.control.cluster_display.set(displays).unwrap();
                }
                let mut workers = Vec::new();
                let commands = Commands::with_source_since(&info, &reply, f.session.clone(), since, &mut workers,
                    |_| true, |_, _, _| Some(FixtureMap), ready_map, None);
                commands.handle("showUI", &command(requested, MAP_URL));
                assert!(f.session.control.cluster_display.get().is_none());
                assert!(commands.ingress.is_none() && workers.is_empty());
            }
        }
    }

    #[test]
    fn idc23_requires_complementary_views_and_respects_explicit_suggestions() {
        let model = "IDC23-F78-BMW-26-11";
        let stage = "fc507e30-80a7-4fa4-9ff0-de15941b6641";
        for scale in [1,2] {
            let panel = |id: &str, w, h, view, safe| idc23_panel(scale,id,w,h,view,safe);
            let full = [0,0,1920,960];
            let main = panel(MAIN,1920,960,full,full);
            let ic = panel(AUX,1792,718,[0,0,1792,718],[650,150,492,420]);
            let region = [890,84,970,716];
            let other = panel(stage,1920,960,region,region);
            let resolve = |name: &str, second: Value, urls: Option<Value>| {
                let mut screens = vec![ic.clone(), main.clone(), second];
                if scale == 2 { screens.reverse(); }
                let mut fields = vec![("model",Value::str(name)),("displays",Value::array(screens))];
                if let Some(list) = urls { fields.push(("altScreenSuggestUIURLs",list)); }
                Offer::AwaitingDisplays.resolve(&Value::dict(fields),&accepted_alt_screen()).unwrap()
            };
            let chosen = resolve(model,other.clone(),None);
            assert_eq!(chosen.len(),1);
            assert!(chosen[0].bmw_instrument && chosen[0].initial_map.is_none());
            assert_eq!(chosen[0].uuid,AUX);
            assert_eq!(chosen[0].suggest_urls,[INSTRUMENT_ROOT,MAP_URL]);
            assert_eq!(chosen[0].background,[0,0,1792,718].map(|v| v*scale as i32));
            assert_eq!(chosen[0].safe,[650,150,492,420].map(|v| v*scale as i32));
            assert!(resolve(model,other.clone(),Some(Value::array(vec![])))[0].suggest_urls.is_empty());
            assert_eq!(resolve("MGU-55",other,None).len(),2);
            let ambiguous = resolve(model,panel(stage,1920,960,full,region),
                Some(Value::array(vec![Value::str(MAP_URL)])));
            assert_eq!(ambiguous.len(),2);
            assert!(ambiguous.iter().all(|d| !d.bmw_instrument && d.suggest_urls.is_empty()));
            let wrong_size = resolve(model,panel(stage,1921,960,region,region),
                Some(Value::array(vec![Value::str(MAP_URL)])));
            assert_eq!(wrong_size.len(),2);
            assert!(wrong_size.iter().all(|d| d.suggest_urls.is_empty()));
        }
    }

    #[test]
    fn mhi2q_legacy_main_requires_an_unambiguous_pair() {
        let main = |id: &str| Value::dict(vec![("uuid",Value::str(id))]);
        let ic = || display(111, MHI2Q_IC);
        assert!(mhi2q_legacy_main(&[main(MAIN), ic()]));
        assert!(mhi2q_legacy_main(&[display(111,KAMGURGUL_IC), main(MAIN)]));
        let custom = |url: &str| Value::dict(vec![("type",Value::int(111)),("uuid",Value::str(AUX)),("initialURL",Value::str(url))]);
        assert!(mhi2q_legacy_main(&[custom(INSTRUMENT_ROOT), main(MAIN)]));
        assert!(!mhi2q_legacy_main(&[custom("maps:/car/instrumentcluster/instructioncard"), main(MAIN)]));
        assert!(!mhi2q_legacy_main(&[main(MAIN), display(111,AUX)]));
        assert!(!mhi2q_legacy_main(&[main(MHI2Q_IC), ic()]));
        assert!(!mhi2q_legacy_main(&[main("bad"), ic()]));
        assert!(!mhi2q_legacy_main(&[main(MAIN), main(AUX), ic()]));
        assert!(!mhi2q_legacy_main(&[display(333,MAIN), ic()]));
        assert!(!mhi2q_legacy_main(&[Value::dict(vec![("uuid",Value::str(MAIN)),("uid",Value::str(AUX))]),ic()]));
        let panel = |uid: &str| Value::dict(vec![("uuid",Value::str(MHI2Q_IC)),("uid",Value::str(uid)),
            ("type",Value::int(111)),("widthPixels",Value::int(1440)),("heightPixels",Value::int(542)),
            ("initialURL",Value::str("maps:/car/instrumentcluster/map")),("maxFPS",Value::int(30))]);
        assert!(!mhi2q_legacy_main(&[main(MAIN), panel(AUX)]));
        let actual = Value::dict(vec![("displays",Value::array(vec![
            Value::dict(vec![("uuid",Value::str(MAIN)),("uid",Value::str(MAIN))]), panel(MHI2Q_IC)]))]);
        let parsed = Display::inspect_for_session(&actual, |_,_,_| {}, || 30);
        assert_eq!(parsed.len(),1);
        assert_eq!(parsed[0].uuid, MHI2Q_IC);
        assert!(parsed[0].initial_map.is_some());
        // Without an Android MHI2Q session, the exception is disabled.
        assert!(declared(vec![main(MAIN), ic()]).is_none());
    }

    #[test]
    fn mhi2q_rate_is_bounded_by_peer_and_selection() {
        assert_eq!(self_map_rate(MHI2Q_IC,false,30,30),30);
        assert_eq!(self_map_rate(MHI2Q_IC,false,60,30),30);
        assert_eq!(self_map_rate(MHI2Q_IC,false,20,30),20);
        assert_eq!(self_map_rate(MHI2Q_IC,false,30,15),15);
        assert_eq!(self_map_rate(MHI2Q_IC,false,30,0),15);
        assert_eq!(self_map_rate(AUX,false,30,30),30);
        assert_eq!(self_map_rate(KAMGURGUL_IC,false,24,30),24);
        assert_eq!(self_map_rate(AUX,false,30,0),15);
        assert_eq!(self_map_rate(BMW_IC_UUID,false,30,0),30);
    }

    #[test]
    fn mhi2q_dynamic_zoom_requires_current_display_and_live_reader() {
        for id in [KAMGURGUL_IC, AUX] {
            let ingress = Ingress::default();
            let now = Instant::now();
            let grant = Arc::new(AtomicBool::new(true));
            let rx = ingress.attach(id.into(), now, Request { grant: Some(grant.clone()), grant_since: Some(now), ..Default::default() });
            let old = ingress.zoom_grant(id, now).unwrap();
            assert!(old.live());
            assert!(ingress.zoom_grant(MHI2Q_IC, now).is_none());
            drop(rx);
            assert!(!old.live());
            assert!(ingress.zoom_grant(id, now).is_none());
        }
    }

    #[test]
    fn mhi2q_zoom_rejects_wrong_screen_stale_and_retired_requests() {
        let ingress = Ingress::default();
        let now = Instant::now();
        let cmd = |id: &str, dir: i64| Value::dict(vec![("params",Value::dict(vec![
            ("uuid",Value::str(id)),("zoomDirection",Value::int(dir))]))]);
        assert_eq!(ingress.zoom_with(&cmd(MHI2Q_IC,2),now,|_,_| false).unwrap_err().0,400);
        assert_eq!(ingress.zoom(&cmd(MAIN,0),now).unwrap_err().0,501);
        assert!(ingress.zoom_grant(MHI2Q_IC, now).is_none());
        let grant = Arc::new(AtomicBool::new(true));
        let _rx = ingress.attach(MHI2Q_IC.into(), now, Request {grant: Some(grant.clone()), grant_since: Some(now), ..Default::default()});
        assert!(ingress.zoom_grant(MHI2Q_IC, now).is_some());
        for dir in [0,1] {
            let mut observed = None;
            assert!(ingress.zoom_with(&cmd(MHI2Q_IC,dir),now,|d,_| { observed = Some(d); true }).is_ok());
            assert_eq!(observed,Some(dir as i32));
        }
        assert!(ingress.zoom_with(&cmd(MHI2Q_IC,1),now,|_,_| false).is_err());
        assert!(ingress.zoom_grant(MHI2Q_IC, now-Duration::from_millis(1)).is_none());
        let queued = ingress.zoom_grant(MHI2Q_IC,now).unwrap();
        assert!(queued.live());
        assert!(ingress.zoom_grant(MAIN,now).is_none());
        grant.store(false, Ordering::Release);
        assert!(!queued.live());
        assert!(ingress.zoom_grant(MHI2Q_IC, now).is_none());
        ingress.disable();
        assert!(ingress.zoom_grant(MHI2Q_IC, now).is_none());
    }

    fn aux() -> Display { declared(vec![display(111,AUX),display(110,MAIN)]).unwrap() }

    #[test]
    fn hcp3_extended_display_preserves_view_and_rejects_aliases() {
        let main = "6835436e3d732022-1b01f5ac-4fba-b9d1-6b1fe3527cb75c58ec71ca";
        let id = "47f30ee3575830a7-616f22ab-4834-9a5b-599e6948652201f12cc28c90";
        let panel = idc23_panel(1, id, 1920, 638, [0,0,1920,458], [618,64,684,334]);
        for pair in [vec![panel.clone(), display(110, main)], vec![display(110, main), panel.clone()]] {
            let info = Value::dict(vec![("displays", Value::array(pair)),
                ("altScreenSuggestUIURLs", Value::array(vec![]))]);
            assert!(hcp3_empty_map_offer(&info, main, id));
            assert!(!hcp3_empty_map_offer(&info, id, main));
        }
        let screen = declared(vec![panel.clone(),display(110,main)]).unwrap();
        assert_eq!(screen.uuid,id);
        assert_eq!(screen.safe,[618,64,684,334]);
        assert!(!screen.bmw_instrument);
        assert!(declared(vec![panel,display(110,&id.to_uppercase())]).is_none());
        for bad in [id.replace('7',"g"), id.replace('-',"_"), id[..59].to_string(),
            "0000000000000000-00000000-0000-0000-000000000000000000000000".into()] {
            assert!(declared(vec![display(110,main),display(111,&bad)]).is_none());
        }
    }

    #[test]
    fn hcp3_probe_does_not_guess_missing_lists_or_override_other_content() {
        let pair = |panel| Value::array(vec![display(110, MAIN), panel]);
        let info = |panels| Value::dict(vec![("displays", panels), ("altScreenSuggestUIURLs", Value::array(vec![]))]);
        let panel = display(111, AUX);
        let eligible = |value: Value| hcp3_empty_map_offer(&value, MAIN, AUX);
        assert!(eligible(info(pair(panel.clone()))));
        let mut main = display(110, MAIN);
        let Value::Dict(fields) = &mut main else { unreachable!() };
        fields.push((Value::str("uid"), Value::str(AUX)));
        assert!(!eligible(info(Value::array(vec![panel.clone(), main]))));
        for (view_id, safe_id) in [(AUX, AUX), (MAIN, AUX), (AUX, MAIN)] {
            let mut changed = panel.clone();
            let Value::Dict(fields) = &mut changed else { unreachable!() };
            let view = Value::dict(vec![("displayUUID", Value::str(view_id)),
                ("safeArea", Value::dict(vec![("uid", Value::str(safe_id))]))]);
            fields.push((Value::str("viewAreas"), Value::array(vec![view])));
            assert_eq!(eligible(info(pair(changed))), view_id == AUX && safe_id == AUX);
        }
        assert!(!eligible(Value::dict(vec![("displays", pair(panel.clone()))])));
        for urls in [Value::int(0), Value::array(vec![Value::str("music:")]), Value::array(vec![Value::str(MAP_URL)])] {
            assert!(!eligible(Value::dict(vec![("displays", pair(panel.clone())), ("altScreenSuggestUIURLs", urls)])));
        }
        for (key, value) in [("initialURL", Value::str("music:")), ("initialURL", Value::int(0)),
            ("initialURL", Value::str(MAP_URL)), ("displayUUID", Value::str(MAIN)),
            ("altScreenSuggestUIURLs", Value::array(vec![Value::str("music:")]))] {
            let mut changed = panel.clone();
            let Value::Dict(fields) = &mut changed else { unreachable!() };
            fields.push((Value::str(key), value));
            assert!(!eligible(info(pair(changed))), "{key}");
        }
        let mut duplicate = info(pair(panel.clone()));
        let Value::Dict(fields) = &mut duplicate else { unreachable!() };
        fields.push((Value::str("altScreenSuggestUIURLs"), Value::array(vec![])));
        assert!(!eligible(duplicate));
        assert!(!eligible(info(Value::array(vec![display(110, MAIN), panel, display(111, BMW_STAGE_UUID)]))));
    }

    #[test]
    fn pixel_aliases_preserve_instrument_view_and_safe_area_limits() {
        let instrument = |x| Value::dict(vec![("type", Value::int(111)), ("uuid", Value::str(AUX)),
            ("pixelWidth", Value::str("1920")), ("pixelHeight", Value::real(900.0)),
            ("maxFPS", Value::str("1")),
            ("viewAreas", Value::array(vec![Value::dict(vec![
                ("widthPixels", Value::str("1920")), ("heightPixels", Value::int(900)),
                ("safeArea", Value::dict(vec![("originXPixels", Value::str(x)), ("originYPixels", Value::real(100.0)),
                    ("pixelWidth", Value::str("480")), ("pixelHeight", Value::int(500))])),
            ])]))]);
        let parsed = declared(vec![display(110, MAIN), instrument("720")]).unwrap();
        assert_eq!(parsed.background, [0, 0, 1920, 900]);
        assert_eq!(parsed.safe, [720, 100, 480, 500]);
        assert_eq!(parsed.encoder_fps, 1);
        for x in ["1441", "-1", "0.3", "abc"] {
            assert!(declared(vec![display(110, MAIN), instrument(x)]).is_none());
        }
    }

    #[test]
    fn display_declaration_instrument_uses_same_aliases_and_exact_types_as_main() {
        let main = Value::dict(vec![("type", Value::str("110")), ("UUID", Value::Uid(77))]);
        let instrument = |kind| Value::dict(vec![("type", kind), ("displayUUID", Value::str(AUX)),
            ("widthPixels", Value::int(1280)), ("heightPixels", Value::int(720))]);
        for kind in [Value::str("111"), Value::real(111.0)] {
            let aux = instrument(kind);
            assert_eq!(declared(vec![aux.clone(), main.clone()]).unwrap().uuid, AUX);
            assert!(declared(vec![aux, display(110, AUX)]).is_none());
        }
        assert!(declared(vec![main, instrument(Value::real(111.5))]).is_none());
    }

    #[test]
    fn session_info_diagnostic_identifies_an_invalid_selected_view_and_redacts_uuid() {
        let mut aux = display(111, AUX);
        let Value::Dict(fields) = &mut aux else { unreachable!() };
        fields.extend([
            (Value::str("viewAreas"), Value::array(vec![Value::dict(vec![
                ("originXPixels", Value::int(0)),
                ("originYPixels", Value::int(0)),
                ("widthPixels", Value::int(1280)),
                ("heightPixels", Value::int(720)),
                ("safeArea", Value::dict(vec![
                    ("originXPixels", Value::int(100)),
                    ("widthPixels", Value::int(1280)),
                    ("heightPixels", Value::int(720)),
                ])),
            ])])),
            (Value::str("initialViewArea"), Value::int(0)),
        ]);
        let info = Value::dict(vec![("displays", Value::array(vec![display(110, MAIN), aux]))]);
        let mut logs = Vec::new();
        let selected = Offer::AwaitingDisplays.resolve_with_diagnostics(&info, &accepted_alt_screen(), false, |line| logs.push(line));
        assert!(selected.is_none());
        let diagnostic = logs.join("\n");
        assert!(diagnostic.contains("rejected=initial_view_invalid_safe_area_rect"));
        assert!(diagnostic.contains("widthPixels=1280 heightPixels=720 initialViewArea=0 viewAreas=1"));
        assert!(diagnostic.contains("safeArea=(100,absent,1280,720)"));
        assert!(!diagnostic.contains(MAIN));
        assert!(!diagnostic.contains(AUX));
    }

    #[test]
    fn session_info_diagnostic_distinguishes_early_display_mismatch_from_invalid_metadata() {
        let info = Value::dict(vec![("displays", Value::array(vec![display(110, MAIN), display(111, AUX)]))]);
        let mut early = aux();
        early.width /= 2;
        let mut logs = Vec::new();
        let selected = Offer::Declared(early).resolve_with_diagnostics(&info, &accepted_alt_screen(), false, |line| logs.push(line));
        assert!(selected.is_none());
        let diagnostic = logs.join("\n");
        assert!(diagnostic.contains("candidate=valid"));
        assert!(diagnostic.contains("rejected=early_display_canvas_mismatch"));
    }

    #[test]
    fn explicitly_declared_cluster_can_negotiate_under_minimal_or_other_profiles() {
        let info = Value::dict(vec![("displays",Value::array(vec![display(110,MAIN),display(111,AUX)]))]);
        for minimal in [false, true] { for bmw in [false, true] {
            let offer = Offer::prepare_with_sources(&info, true, minimal, bmw, false, |_| true, || true).unwrap();
            assert!(matches!(offer, Offer::Declared(_)));
            assert!(offer.resolve(&info, &Value::dict(vec![])).is_none());
            let accepted = Value::dict(vec![("enabledFeatures",Value::array(vec![Value::str("altScreen")]))]);
            assert_eq!(offer.resolve(&info, &accepted).unwrap()[0].uuid, AUX);
        } }
        assert!(Offer::prepare_with_sources(&info, false, false, false, false, |_| true, || true).is_none());
        assert!(Offer::prepare_with_sources(&info, true, false, false, false, |_| false, || true).is_none());
        assert!(Offer::prepare_with_sources(&Value::dict(vec![]), true, true, false, false, |_| true, || true).is_none());
    }

    #[test]
    fn bmw_instrument_behavior_follows_the_declared_uuid_after_a_generic_offer() {
        let info = Value::dict(vec![("displays",Value::array(vec![display(110,MAIN),display(111,BMW_IC_UUID)]))]);
        let accepted = Value::dict(vec![("enabledFeatures",Value::array(vec![Value::str("altScreen")]))]);
        let resolved = Offer::AwaitingDisplays.resolve(&info, &accepted).unwrap();
        assert!(resolved[0].bmw_instrument);
        assert_eq!(resolved[0].suggest_urls, vec![INSTRUMENT_ROOT, MAP_URL]);
    }

    #[test]
    fn minimal_bootstrap_only_offers_an_undeclared_display_after_a_receiver_map_hint() {
        let info = Value::dict(vec![("altScreenSuggestUIURLs",Value::array(vec![Value::str(MAP_URL)]))]);
        let offer = Offer::prepare_with_sources(&info, true, true, false, false, |_| true, || true).unwrap();
        assert!(matches!(offer, Offer::AwaitingDisplays));
        let accepted = Value::dict(vec![("enabledFeatures",Value::array(vec![Value::str("altScreen")]))]);
        assert!(offer.resolve(&info, &accepted).is_none()); // A URL never invents a stream UUID or its dimensions.
        let mut malformed = info.clone();
        if let Value::Dict(fields) = &mut malformed {
            fields.push((Value::str("displays"),Value::array(vec![display(111,MAIN)])));
        }
        assert!(Offer::prepare_with_sources(&malformed, true, true, false, false, |_| true, || true).is_none());
    }
    #[test]
    fn final_auxiliary_rate_and_uuid_letter_case_do_not_invalidate_an_early_offer() {
        let reply = Value::dict(vec![("enabledFeatures", Value::array(vec![Value::str("altScreen")]))]);
        let mut late = display(111, &AUX.to_uppercase());
        if let Value::Dict(fields) = &mut late { fields.push((Value::str("maxFPS"), Value::int(1))); }
        let info = Value::dict(vec![("displays", Value::array(vec![display(110, MAIN), late]))]);
        assert_eq!(Offer::Declared(aux()).resolve(&info, &reply).unwrap()[0].encoder_fps, 1);
        let other = Display { uuid: "ba0f617b-aa63-4f5a-97ee-fdb1d85a7170".into(), ..aux() };
        assert!(Offer::Declared(other).resolve(&info, &reply).is_none());
    }

    #[tokio::test(start_paused = true)]
    async fn instrument_336_bmw_refreshes_unchanged_guidance_at_bounded_rate() {
        for (bmw, fps, ms) in [(true, 5, 200), (true, 2, 500), (true, 1, 1000), (false, 2, 1120)] {
            let (_tx, mut rx) = watch::channel(Request::default());
            let display = Display { bmw_instrument: bmw, encoder_fps: fps, ..aux() };
            let start = tokio::time::Instant::now();
            tokio::time::advance(Duration::from_millis(120)).await;
            wait_for_next_map_frame(&mut rx, |_| true, (0, 1), 0, 0, &display, ready_map, Some((1, 0)), start).await;
            assert_eq!(start.elapsed(), Duration::from_millis(ms));
        }
    }
    fn command(id: &str, url: &str) -> Value {
        Value::dict(vec![("params",Value::dict(vec![("uuid",Value::str(id)),("url",Value::str(url))]))])
    }

    fn stop_request() -> Vec<u8> {
        let mut stop = command(AUX, "");
        let Value::Dict(fields) = &mut stop else { unreachable!() };
        fields.push((Value::str("type"), Value::str("stopUI")));
        let payload = bplist::encode(&stop);
        let mut wire = format!("POST /command RTSP/1.0\r\nCSeq: 5\r\nContent-Length: {}\r\n\r\n", payload.len()).into_bytes();
        wire.extend_from_slice(&payload);
        wire
    }
    #[tokio::test]
    async fn duplicate_auxiliary_uuid_leaves_main_keyframe_dispatch_available() {
        use crate::screen_resource::tests::Fixture;
        let mut f = Fixture::new(crate::modes::Modes::initial()).await;
        Arc::get_mut(&mut f.session).unwrap().uuid = MAIN.into();
        let info = Value::dict(vec![("displays", Value::array(vec![
            display(110, MAIN), display(111, &MAIN.to_uppercase()), display(111, AUX),
        ]))]);
        let commands = Commands::new(&info, &Value::Null, f.session.clone(), Instant::now(), false, &mut Vec::new());
        let main = command(MAIN, "");
        assert!(!commands.handle("forceKeyFrame", &main));
        assert!(crate::receiver_ui::main_target(&main, Some(MAIN)));
        assert!(commands.handle("forceKeyFrame", &command(AUX, "")));
    }

    // A 64x48, single-frame x264 baseline encode, with the optional SEI removed.
    const SAMPLE: &[u8] = &[0,0,0,1,103,66,192,10,217,4,123,1,16,0,0,3,0,16,0,0,3,0,40,241,34,100,128,
        0,0,0,1,104,203,131,203,32,0,0,1,101,136,132,4,188,152,160,0,56,163,39,39,39,93,117,215,93,117,215,128];
    struct FixtureMap;
    impl MapSource for FixtureMap {
        fn sample(&self, _: Sample) -> Option<Vec<u8>> { Some(SAMPLE.to_vec()) }
    }

    #[tokio::test]
    async fn slow_card_permission_does_not_block_stop_or_authorize_a_new_selection() {
        struct SlowPermission(tokio::sync::Notify, std::sync::Mutex<std::sync::mpsc::Receiver<bool>>, Arc<tokio::sync::Semaphore>);
        impl MapSource for SlowPermission {
            fn sample(&self, _: Sample) -> Option<Vec<u8>> { None }
            fn verification_gate(&self) -> Option<&Arc<tokio::sync::Semaphore>> { Some(&self.2) }
            fn verify_write(&self) -> bool {
                self.0.notify_one();
                self.1.lock().unwrap().recv_timeout(Duration::from_secs(3)).unwrap_or(false)
            }
        }
        let (reply, response) = std::sync::mpsc::channel();
        let source = Arc::new(SlowPermission(tokio::sync::Notify::new(), std::sync::Mutex::new(response), Arc::new(tokio::sync::Semaphore::new(1))));
        let (tx, rx) = watch::channel(Request::default());
        let old = source.clone();
        let old_rx = rx.clone();
        let task = tokio::spawn(async move { map_write_allowed(&old, &old_rx, VERIFY_LIMIT, |r| r.show_revision != 0).await });
        tokio::time::timeout(Duration::from_secs(1), source.0.notified()).await.unwrap();
        tx.send_modify(|state| state.show_revision += 1);
        assert!(!tokio::time::timeout(Duration::from_secs(1), task).await.unwrap().unwrap());
        // No change in selection: a hung check must not stall the next frame or start another worker.
        assert!(!map_write_allowed(&source, &rx, Duration::from_millis(25), |_| false).await);
        assert_eq!(source.2.available_permits(), 0);
        reply.send(true).unwrap(); // stale successful result
        reply.send(false).unwrap();
        assert!(!map_write_allowed(&source, &rx, VERIFY_LIMIT, |r| r.show_revision != 1).await);
        reply.send(true).unwrap();
        assert!(map_write_allowed(&source, &rx, VERIFY_LIMIT, |r| r.show_revision != 1).await);
        assert!(!map_write_allowed(&source, &rx, Duration::from_millis(80), |_| false).await);
        assert_eq!(source.2.available_permits(), 0);
        reply.send(true).unwrap();
        reply.send(false).unwrap();
        assert!(!map_write_allowed(&source, &rx, VERIFY_LIMIT, |_| false).await);
        reply.send(true).unwrap();
        assert!(map_write_allowed(&source, &rx, VERIFY_LIMIT, |_| false).await);
    }

    fn startup_info(url: Option<&str>) -> Value {
        let mut instrument = vec![
            ("type", Value::int(111)), ("uuid", Value::str(AUX)),
            ("widthPixels", Value::int(64)), ("heightPixels", Value::int(48)),
        ];
        if let Some(url) = url { instrument.push(("initialURL", Value::str(url))); }
        Value::dict(vec![("displays", Value::array(vec![display(110, MAIN), Value::dict(instrument)]))])
    }

    fn accepted_alt_screen() -> Value {
        Value::dict(vec![("enabledFeatures", Value::array(vec![Value::str("altScreen")]))])
    }

    #[test]
    fn hcp3_diagnostics_distinguish_panel_hints_without_promoting_them_to_map_grants() {
        let empty = startup_info(None);
        assert_eq!(hcp3_declarations(&empty),
            "altScreenSuggestUIURLs=absent type111[0].initialURL=absent panel_suggestions=absent");
        let mut panel = display(111, AUX);
        let Value::Dict(fields) = &mut panel else { unreachable!() };
        fields.push((Value::str("initialURL"), Value::str("maps:/car/instrumentcluster?mapsPresentation=instructioncard")));
        fields.push((Value::str("altScreenSuggestUIURLs"), Value::array(vec![Value::str("maps:/car/instrumentcluster/map?private=secret")])));
        let info = Value::dict(vec![("displays", Value::array(vec![panel, display(110, MAIN)])),
            ("altScreenSuggestUIURLs", Value::array(vec![Value::str("other:/secret")]))]);
        assert_eq!(hcp3_declarations(&info),
            "altScreenSuggestUIURLs=no_map type111[0].initialURL=non_map_or_unsupported panel_suggestions=map");
        let validated = Display::declared(&info).unwrap();
        assert!(validated.initial_map.is_none() && validated.suggest_urls.is_empty());
        assert!(validated.initial_other_content);
    }

    #[test]
    fn hcp3_main_ui_cannot_consume_the_instrument_trace_budget() {
        let ingress = Ingress::default();
        ingress.enable_hcp3_diagnostics(23);
        let at = Instant::now();
        for _ in 0..16 {
            ingress.queue("showUI", &command(MAIN, "music:"), at, || true);
            ingress.queue("stopUI", &command(MAIN, ""), at, || true);
        }
        assert_eq!(ingress.trace_count.load(Ordering::Relaxed), 0);
        ingress.queue("showUI", &command(AUX, MAP_URL), at, || true);
        let rx = ingress.attach(AUX.into(), at, Request::default());
        assert!(rx.borrow().has_live_grant());
        for _ in 0..16 {
            ingress.queue("showUI", &command(MAIN, MAP_URL), at, || true);
        }
        ingress.queue("stopUI", &command(AUX, ""), at + Duration::from_millis(1), || true);
        assert_eq!(ingress.trace_count.load(Ordering::Relaxed), 2);
        assert!(!rx.borrow().has_live_grant());
    }

    #[test]
    fn hcp3_lost_early_stop_disables_only_the_unsolicited_probe() {
        let at = Instant::now();
        let ingress = Ingress::default();
        ingress.queue("stopUI", &command(AUX, ""), at, || true);
        for _ in 0..32 { ingress.queue("showUI", &command(MAIN, MAP_URL), at, || true); }
        let rx = ingress.attach(AUX.into(), at, Request { hcp3_receiver: true, ..Default::default() });
        assert!(!rx.borrow().allows_hcp3_probe());
        assert!(rx.borrow().hcp3_receiver);
        assert!(!rx.borrow().has_live_grant());
        ingress.queue("showUI", &command(AUX, MAP_URL), at + Duration::from_secs(1), || true);
        assert!(rx.borrow().has_live_grant());
    }

    #[test]
    fn hcp3_trace_observes_early_show_and_stop_without_changing_selection() {
        let at = Instant::now();
        for early_show in [false, true] {
            let ingress = Ingress::default();
            ingress.enable_hcp3_diagnostics(23);
            ingress.queue("showUI", &command(MAIN, MAP_URL), at, || true);
            if early_show { ingress.queue("showUI", &command(AUX, MAP_URL), at, || true); }
            let rx = ingress.attach(AUX.into(), at, Request::default());
            assert_eq!(hcp3_selection(&rx.borrow()), if early_show { "showUI_map" } else { "waiting_for_map_showUI" });
            assert_eq!(rx.borrow().has_live_grant(), early_show);
            ingress.queue("showUI", &command(AUX, MAP_URL), at + Duration::from_millis(1), || true);
            assert_eq!(rx.borrow().show_revision, 1);
            assert_eq!(hcp3_selection(&rx.borrow()), "showUI_map");
            ingress.queue("stopUI", &command(AUX, ""), at + Duration::from_millis(2), || true);
            assert_eq!(hcp3_selection(&rx.borrow()), "stopUI");
            assert!(!rx.borrow().has_live_grant());
        }
    }

    #[tokio::test]
    async fn initial_map_starts_after_current_main_idr_without_show_ui() {
        exercise_initial_map(false, Offer::AwaitingDisplays).await;
    }

    #[tokio::test]
    async fn early_stop_ui_cancels_the_initial_map_until_an_explicit_show_ui() {
        exercise_initial_map(true, Offer::AwaitingDisplays).await;
    }

    #[tokio::test]
    async fn bmw_profile_starts_the_declared_map_without_a_fixed_ic_uuid() {
        exercise_initial_map(false, Offer::BmwInstrument).await;
    }

    async fn exercise_initial_map(stop_before_main: bool, offer: Offer) {
        use crate::screen_resource::tests::{Fixture, read, reply};
        use tokio::{io::AsyncReadExt, net::{TcpListener, TcpStream}, time::timeout};
        let mut f = Fixture::new(crate::modes::Modes::initial()).await;
        Arc::get_mut(&mut f.session).unwrap().uuid = MAIN.into();
        let info = startup_info(Some(MAP_URL));
        let session_reply = accepted_alt_screen();
        let selected = offer.resolve(&info, &session_reply).unwrap();
        f.session.control.cluster_display.set(selected).unwrap();
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &session_reply, f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(FixtureMap), ready_map);
        if stop_before_main {
            assert!(commands.handle("stopUI", &command(AUX, MAP_URL)));
        }
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (_peer, _) = listener.accept().await.unwrap();
        let mut main = ScreenSender::new(socket.into_split().1, ScreenCipher::ChaCha([1;32]), 64, 48, false);
        main.attach_diagnostics(f.session.params.pipeline.clone(), 47);
        main.send_video_annexb(&[0,0,1,0x41,9], 1000).await.unwrap();
        let mut byte = [0];
        assert!(timeout(Duration::from_millis(50), f.car.read(&mut byte)).await.is_err());
        main.send_video_annexb(SAMPLE, 2000).await.unwrap();
        if stop_before_main {
            assert!(timeout(Duration::from_millis(50), f.car.read(&mut byte)).await.is_err());
            assert!(commands.handle("showUI", &command(AUX, BMW_MAP_URL)));
        }
        let setup = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
        assert!(setup.first_line.starts_with("SETUP "));
        let body = bplist::parse(&setup.body).unwrap();
        let aux = setup_stream::select(&body, 111, false).unwrap();
        assert_eq!(aux.get("uuid").and_then(Value::as_str), Some(AUX));
        reply(&mut f.car, &setup, 400, &[]).await;
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[tokio::test]
    async fn only_negotiated_available_auxiliary_map_can_seed_the_initial_request() {
        use crate::screen_resource::tests::Fixture;
        for (url, accepted, available, expected) in [
            (None, true, true, Some(false)),
            (Some("maps:/car/instrumentcluster/map?x=1"), true, true, Some(true)),
            (Some(INSTRUMENT_ROOT), true, true, Some(true)),
            (Some(INSTRUMENT_ROOT), false, true, None),
            (Some("maps:/car/instrumentcluster?mapsPresentation=instructioncard"), true, true, Some(false)),
            (Some("maps:/car/instrumentcluster/instructioncard?showETA=yes"), true, true, Some(false)),
            (Some(BMW_MAP_URL), true, true, Some(true)),
            (Some(MAP_URL), false, true, None),
            (Some(MAP_URL), true, false, None),
            (Some(MAP_URL), true, true, Some(true)),
        ] {
            let mut f = Fixture::new(crate::modes::Modes::initial()).await;
            Arc::get_mut(&mut f.session).unwrap().uuid = MAIN.into();
            let info = startup_info(url);
            let reply = if accepted { accepted_alt_screen() } else { Value::Null };
            f.session.control.cluster_display.set(vec![Display::declared(&info).unwrap()]).unwrap();
            let mut workers = Vec::new();
            let available: fn(&Display) -> bool = if available { |_| true } else { |_| false };
            let commands = Commands::with_source(&info, &reply, f.session.clone(), &mut workers,
                available, |_, _, _| Some(FixtureMap), ready_map);
            let seeded = commands.ingress.as_ref().map(|ingress| match &*ingress.state.lock() {
                IngressState::Active { request, .. } => request.borrow().grant.is_some(),
                _ => unreachable!(),
            });
            assert_eq!(seeded, expected);
            drop(commands);
            for worker in workers { worker.await.unwrap(); }
        }
    }

    #[tokio::test]
    async fn suggestion_waits_for_usable_pixels_then_requests_the_advertised_display() {
        use crate::screen_resource::tests::{Fixture, read, reply};
        use tokio::{io::AsyncReadExt, net::{TcpListener, TcpStream}, time::timeout};
        static PIXELS: AtomicBool = AtomicBool::new(false);
        static PROBED: AtomicBool = AtomicBool::new(false);
        struct StartingMap;
        impl MapSource for StartingMap {
            fn has_image(_: &Display, _: u64) -> bool {
                PROBED.store(true, Ordering::Release);
                PIXELS.load(Ordering::Acquire)
            }
            fn sample(&self, _: Sample) -> Option<Vec<u8>> { Some(SAMPLE.to_vec()) }
        }
        let mut f = Fixture::new(crate::modes::Modes::initial()).await;
        Arc::get_mut(&mut f.session).unwrap().uuid = MAIN.into();
        let mut info = startup_info(None);
        let Value::Dict(fields) = &mut info else { unreachable!() };
        fields.push((Value::str("altScreenSuggestUIURLs"), Value::array(vec![Value::str(MAP_URL)])));
        let session_reply = accepted_alt_screen();
        f.session.control.cluster_display.set(Offer::AwaitingDisplays.resolve(&info, &session_reply).unwrap()).unwrap();
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &session_reply, f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(StartingMap), ready_map);
        let mut byte = [0];
        assert!(timeout(Duration::from_millis(50), f.car.read(&mut byte)).await.is_err());
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (_peer, _) = listener.accept().await.unwrap();
        let mut main = ScreenSender::new(socket.into_split().1, ScreenCipher::ChaCha([1;32]), 64, 48, false);
        main.attach_diagnostics(f.session.params.pipeline.clone(), 47);
        main.send_video_annexb(SAMPLE, 1000).await.unwrap();
        timeout(Duration::from_secs(2), async {
            while !PROBED.load(Ordering::Acquire) { tokio::time::sleep(Duration::from_millis(10)).await; }
        }).await.unwrap();
        assert!(timeout(Duration::from_millis(100), f.car.read(&mut byte)).await.is_err());
        PIXELS.store(true, Ordering::Release);
        let suggestion = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
        assert!(suggestion.first_line.starts_with("POST /command "));
        let body = bplist::parse(&suggestion.body).unwrap();
        assert_eq!(body.get("type").and_then(Value::as_str), Some("suggestUI"));
        assert_eq!(body.get("params").and_then(|params| params.get("urls")), Some(&Value::array(vec![Value::str(MAP_URL)])));
        assert!(timeout(Duration::from_millis(100), f.car.read(&mut byte)).await.is_err());
        assert!(commands.handle("showUI", &command(AUX, BMW_MAP_URL)));
        let setup = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
        assert!(setup.first_line.starts_with("SETUP "));
        let body = bplist::parse(&setup.body).unwrap();
        assert_eq!(setup_stream::select(&body, 111, false).unwrap().get("uuid").and_then(Value::as_str), Some(AUX));
        reply(&mut f.car, &suggestion, 200, &[]).await;
        reply(&mut f.car, &setup, 400, &[]).await;
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    async fn fixture_with_live_main(suggest: bool) -> (crate::screen_resource::tests::Fixture, Value, ScreenSender, tokio::net::TcpStream) {
        fixture_with_live_main_display(suggest, AUX, Offer::AwaitingDisplays).await
    }

    async fn fixture_with_live_main_display(suggest: bool, uuid: &str, offer: Offer) -> (crate::screen_resource::tests::Fixture, Value, ScreenSender, tokio::net::TcpStream) {
        let main_uuid = if uuid == DIPLAY_ALT_UUID { DIPLAY_MAIN_UUID } else { MAIN };
        let mut displays = vec![display(110, main_uuid),
            Value::dict(vec![("type", Value::int(111)), ("uuid", Value::str(uuid)),
                ("widthPixels", Value::int(64)), ("heightPixels", Value::int(48))])];
        if matches!(offer, Offer::BmwInstrument) { displays.push(display(111, BMW_STAGE_UUID)); }
        let mut info = Value::dict(vec![("displays", Value::array(displays))]);
        if suggest {
            let Value::Dict(fields) = &mut info else { unreachable!() };
            fields.push((Value::str("altScreenSuggestUIURLs"), Value::array(vec![Value::str(MAP_URL)])));
        }
        fixture_with_info(info, main_uuid, offer).await
    }

    async fn fixture_with_info(info: Value, main_uuid: &str, offer: Offer)
        -> (crate::screen_resource::tests::Fixture, Value, ScreenSender, tokio::net::TcpStream) {
        fixture_with_profile(info, main_uuid, offer, false).await
    }

    async fn fixture_with_profile(info: Value, main_uuid: &str, offer: Offer, id9_instrument: bool)
        -> (crate::screen_resource::tests::Fixture, Value, ScreenSender, tokio::net::TcpStream) {
        use crate::screen_resource::tests::Fixture;
        use tokio::net::{TcpListener, TcpStream};
        let mut f = Fixture::new(crate::modes::Modes::initial()).await;
        let session = Arc::get_mut(&mut f.session).unwrap();
        session.uuid = main_uuid.into();
        if id9_instrument {
            session.params.head_unit_profile = "bmw_id9".into();
            session.params.id9_screen_bootstrap = true;
        }
        let resolved = offer.resolve_with_diagnostics(&info, &accepted_alt_screen(), id9_instrument, |_| {}).unwrap();
        f.session.control.cluster_display.set(resolved).unwrap();
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (peer, _) = listener.accept().await.unwrap();
        let mut main = ScreenSender::new(socket.into_split().1, ScreenCipher::ChaCha([1;32]), 64, 48, false);
        main.attach_diagnostics(f.session.params.pipeline.clone(), 47);
        main.send_video_annexb(SAMPLE, 1000).await.unwrap();
        (f, info, main, peer)
    }

    #[test]
    fn bmw_initial_urls_distinguish_panels_and_redact_unknown_values() {
        let panel = |uuid, urls: Vec<&str>| {
            let mut fields = vec![("type", Value::int(111)), ("uuid", Value::str(uuid))];
            fields.extend(urls.into_iter().map(|url| ("initialURL", Value::str(url))));
            Value::dict(fields)
        };
        let info = |entries| Value::dict(vec![("displays", Value::array(entries))]);
        let summary = bmw_initial_urls(&info(vec![panel(BMW_IC_UUID, vec![MAP_URL]), panel(BMW_STAGE_UUID, vec!["maps:/private?token=x"])]));
        assert!(summary.contains(&format!("IC.initialURL={MAP_URL}")));
        assert!(summary.contains("Stage.initialURL=other"));
        assert!(!summary.contains("private"));
        let summary = bmw_initial_urls(&info(vec![panel(BMW_IC_UUID, vec![])]));
        assert!(summary.contains("IC.initialURL=absent"));
        assert!(summary.contains("Stage.initialURL=display_absent"));
        let summary = bmw_initial_urls(&info(vec![panel(BMW_IC_UUID, vec![INSTRUMENT_ROOT, MAP_URL])]));
        assert!(summary.contains("IC.initialURL=duplicate_field"));
    }

    #[tokio::test]
    async fn foreground_context_is_once_per_page_and_never_opens_the_cluster() {
        use crate::screen_resource::tests::{read, reply};
        use std::sync::atomic::AtomicI64;
        use tokio::{io::AsyncReadExt, time::timeout};
        let (mut f, _info, _main, _peer) = fixture_with_live_main_display(false, BMW_IC_UUID, Offer::BmwInstrument).await;
        let (selection, rx) = watch::channel(Request::default());
        let entry = Arc::new(AtomicI64::new(0));
        let observed = entry.clone();
        let worker = tokio::spawn(report_foreground_map::<FixtureMap>(f.session.clone(), rx, move || observed.load(Ordering::Acquire),
            Duration::from_millis(10), None));
        assert!(timeout(Duration::from_millis(50), f.car.read_u8()).await.is_err());
        for revision in [1, 3] {
            entry.store(revision, Ordering::Release);
            let msg = read(&mut f.car).await;
            assert_eq!(msg.first_line, "POST /command RTSP/1.0");
            let body = bplist::parse(&msg.body).unwrap();
            assert_eq!(body, Value::dict(vec![("type", Value::str("changeUIContext")),
                ("params", Value::dict(vec![("url", Value::str("maps:"))]))]));
            reply(&mut f.car, &msg, 200, &[]).await;
            assert!(timeout(Duration::from_millis(50), f.car.read_u8()).await.is_err());
            entry.store(0, Ordering::Release);
            tokio::time::sleep(Duration::from_millis(20)).await;
            entry.store(revision, Ordering::Release);
            assert!(timeout(Duration::from_millis(50), f.car.read_u8()).await.is_err());
        }
        selection.send_modify(|r| r.selection += 1);
        entry.store(5, Ordering::Release);
        assert!(timeout(Duration::from_millis(50), f.car.read_u8()).await.is_err());
        drop(selection);
        timeout(Duration::from_secs(1), worker).await.unwrap().unwrap();
    }

    #[tokio::test]
    async fn queued_foreground_context_rechecks_the_page_main_connection_and_instrument_stop() {
        use std::sync::atomic::AtomicI64;
        use tokio::{io::AsyncReadExt, time::timeout};
        for revoke in ["home", "stopUI", "main", "disconnect"] {
            let (mut f, _, _main, _peer) = fixture_with_live_main_display(false, BMW_IC_UUID, Offer::BmwInstrument).await;
            let channel = f.session.control.clone();
            let writer = channel.hold_writer_for_test().await;
            let before = channel.last_cseq_for_test();
            let (selection, rx) = watch::channel(Request::default());
            let entry = Arc::new(AtomicI64::new(1));
            let observed = entry.clone();
            let worker = tokio::spawn(report_foreground_map::<FixtureMap>(f.session.clone(), rx, move || observed.load(Ordering::Acquire),
                Duration::from_millis(10), None));
            timeout(Duration::from_secs(1), async {
                while channel.last_cseq_for_test() == before { tokio::task::yield_now().await; }
            }).await.unwrap();
            match revoke {
                "home" => entry.store(0, Ordering::Release),
                "stopUI" => selection.send_modify(|r| r.selection += 1),
                "main" => f.session.params.pipeline.lock().main_video_connection = None,
                _ => f.session.shutdown.request(true),
            }
            drop(writer);
            assert!(timeout(Duration::from_millis(75), f.car.read_u8()).await.is_err(), "{revoke}");
            drop(selection);
            timeout(Duration::from_secs(1), worker).await.unwrap().unwrap();
        }
    }

    #[tokio::test]
    async fn bmw_instrument_suggests_bare_firmware_urls_and_accepts_root_show_with_options() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, time::timeout};
        let (mut f, info, _main, _peer) = fixture_with_live_main_display(false, BMW_IC_UUID, Offer::BmwInstrument).await;
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(FixtureMap), ready_map);
        let hint = timeout(Duration::from_secs(1), read(&mut f.car)).await.unwrap();
        let body = bplist::parse(&hint.body).unwrap();
        assert_eq!(body.get("type").and_then(Value::as_str), Some("suggestUI"));
        assert_eq!(body.get("params").and_then(|params| params.get("urls")), Some(&Value::array(vec![Value::str("maps:/car/instrumentcluster"), Value::str(MAP_URL)])));
        reply(&mut f.car, &hint, 200, &[]).await;
        assert!(timeout(Duration::from_millis(150), f.car.read_u8()).await.is_err());
        assert!(commands.handle("showUI", &command(BMW_IC_UUID, "maps:/car/instrumentcluster?showCompass=user&showETA=yes")));
        let setup = read(&mut f.car).await;
        let body = bplist::parse(&setup.body).unwrap();
        assert_eq!(setup_stream::select(&body, 111, false).unwrap().get("uuid").and_then(Value::as_str), Some(BMW_IC_UUID));
        reply(&mut f.car, &setup, 400, &[]).await;
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[tokio::test]
    async fn instrument_probe_uses_the_confirmed_display_across_profiles() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::time::timeout;
        for (profile, software_receiver, uuid, offer) in [
            ("bmw_id6", false, BMW_IC_UUID, Offer::BmwInstrument),
            ("bmw_id85", false, BMW_IC_UUID, Offer::BmwInstrument),
            ("bmw_id9", false, BMW_IC_UUID, Offer::BmwInstrument),
            ("generic", false, AUX, Offer::AwaitingDisplays),
            ("generic", true, AUX, Offer::AwaitingDisplays),
        ] {
            let (mut f, info, _main, _peer) =
                fixture_with_live_main_display(true, uuid, offer).await;
            let session = Arc::get_mut(&mut f.session).unwrap();
            session.software_receiver = software_receiver;
            session.params.head_unit_profile = profile.into();
            session.params.pipeline.lock().control_ready = true;
            let mut workers = Vec::new();
            let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
                |_| true, |_, _, _| Some(FixtureMap), ready_map);
            let hint = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
            assert_eq!(bplist::parse(&hint.body).unwrap().get("type").and_then(Value::as_str), Some("suggestUI"));
            reply(&mut f.car, &hint, 200, &[]).await;
            let setup = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
            assert!(setup.first_line.starts_with("SETUP "));
            let body = bplist::parse(&setup.body).unwrap();
            assert_eq!(setup_stream::select(&body, 111, false).unwrap().get("uuid").and_then(Value::as_str), Some(uuid));
            reply(&mut f.car, &setup, 503, &[]).await;
            drop(commands);
            timeout(Duration::from_secs(2), workers.pop().unwrap()).await.unwrap().unwrap();
        }
    }

    // x264 Baseline frame whose SPS crops the coded height to 72 pixels.
    const DECLARED_SAMPLE: &[u8] = &[
        0,0,0,1,103,66,192,10,220,98,254,92,4,64,0,0,3,0,64,0,0,3,1,3,196,137,224,
        0,0,0,1,104,206,15,44,128,
        0,0,0,1,101,136,132,4,188,152,160,0,56,163,39,39,39,39,39,93,117,215,
        93,117,215,93,117,215,93,117,215,93,117,215,128,
    ];

    #[tokio::test]
    async fn id9_g48_late_instrument_supersedes_early_stage_before_type111_setup() {
        exercise_id9_late_instrument(G48_MODEL, true, 400).await;
    }

    #[tokio::test]
    async fn id9_g68_show_during_probe_setup_adopts_the_same_video_socket() {
        exercise_id9_late_instrument(G68_MODEL, false, 200).await;
    }

    #[tokio::test]
    async fn id9_g68_uncertain_setup_retires_the_original_connection_before_any_retry() {
        exercise_id9_late_instrument(G68_MODEL, true, 500).await;
    }

    async fn exercise_id9_late_instrument(model: &str, early_show: bool, status: u16) {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, net::TcpListener, time::timeout};
        const STAGE: &str = "fc507e30-80a7-4fa4-9ff0-de15941b6641";
        struct Id9Map;
        impl MapSource for Id9Map {
            fn sample(&self, request: Sample) -> Option<Vec<u8>> {
                if matches!(request, Sample::Next(false, _)) { return Some(vec![0,0,0,1,0x41,0x80]); }
                // Baseline SPS for 140 by 56 macroblocks (2240x896), PPS and IDR.
                Some(vec![0,0,0,1,0x67,0x42,0,0x28,0xf4,0x01,0x18,0x0e,0x32,
                    0,0,0,1,0x68,1, 0,0,0,1,0x65,0x80])
            }
        }
        let main = idc23_panel(1, MAIN, 2880, 960, [0,0,2880,840], [10,4,2860,836]);
        let stage = idc23_panel(1, STAGE, 2880, 960, [894,84,1922,716], [896,84,1918,716]);
        let ic = idc23_panel(1, AUX, 2240, 896, [0,0,2240,896], [814,188,612,526]);
        let early = Value::dict(vec![("displays", Value::array(vec![stage.clone()]))]);
        let offer = Offer::prepare_with_sources(&early, true, false, false, true, |_| false, || true).unwrap();
        assert!(matches!(&offer, Offer::Id9Stage(id) if id == STAGE));
        let screens = if model == G48_MODEL { vec![stage, ic, main] } else { vec![ic, main, stage] };
        let info = Value::dict(vec![("model", Value::str(model)), ("displays", Value::array(screens)),
            ("altScreenSuggestUIURLs", Value::array(vec![Value::str(MAP_URL)]))]);
        let (mut f, info, _main, _peer) = fixture_with_profile(info, MAIN, offer, true).await;
        f.session.params.pipeline.lock().control_ready = true;
        let since = Instant::now();
        let ingress = f.session.control.cluster_ingress();
        let show = command(AUX, MAP_URL);
        if early_show { ingress.queue("showUI", &show, Instant::now(), || true); }
        ingress.queue("showUI", &command(STAGE, MAP_URL), Instant::now(), || true);
        ingress.configure_views(f.session.control.cluster_display.get().unwrap());
        if early_show { ingress.queue("showUI", &show, Instant::now(), || true); }
        let mut workers = Vec::new();
        let commands = Commands::with_source_since(&info, &accepted_alt_screen(), f.session.clone(), since,
            &mut workers, |_| true, |d,_,_| {
                assert_eq!(d.uuid, AUX);
                assert_eq!((d.width, d.height), (2240,896));
                assert_eq!(d.safe, [814,188,612,526]);
                Some(Id9Map)
            }, ready_map, None);
        assert_eq!(workers.len(), 1);
        commands.handle("showUI", &command(STAGE, MAP_URL));
        let limit = Duration::from_secs(3);
        if !early_show {
            let hint = read(&mut f.car).await;
            assert_eq!(bplist::parse(&hint.body).unwrap().get("type").and_then(Value::as_str), Some("suggestUI"));
            reply(&mut f.car, &hint, 200, &[]).await;
        }
        let setup = timeout(limit, read(&mut f.car)).await.unwrap();
        assert!(setup.first_line.starts_with("SETUP "));
        let body = bplist::parse(&setup.body).unwrap();
        let stream = setup_stream::select(&body, 111, false).unwrap();
        assert_eq!(stream.get("uuid").and_then(Value::as_str), Some(AUX));
        let conn = instrument_connection(&setup);
        // Both callbacks predate the SETUP result. Neither requests recovery from a later failure.
        assert!(commands.handle("showUI", &show));
        commands.handle("showUI", &command(STAGE, MAP_URL));
        assert!(commands.handle("showUI", &show));
        match status {
            200 => {
                let video = TcpListener::bind("127.0.0.1:0").await.unwrap();
                reply(&mut f.car, &setup, 200, &instrument_allocation(AUX, conn, &video)).await;
                let (mut socket, _) = timeout(limit, video.accept()).await.unwrap().unwrap();
                assert_eq!(read_instrument_packet(&mut socket).await.0[4], 1);
                assert_eq!(read_instrument_packet(&mut socket).await.0[4], 0);
                commands.handle("showUI", &command(STAGE, MAP_URL));
                assert!(commands.handle("showUI", &show));
                assert_eq!(read_instrument_packet(&mut socket).await.0[4], 0);
                assert!(commands.handle("stopUI", &command(AUX, "")));
                let teardown = read(&mut f.car).await;
                assert!(teardown.first_line.starts_with("TEARDOWN "));
                let body = bplist::parse(&teardown.body).unwrap();
                assert_eq!(setup_stream::select(&body, 111, false).unwrap().get("uuid"), Some(&Value::str(AUX)));
                reply(&mut f.car, &teardown, 200, &[]).await;
            }
            400 => {
                reply(&mut f.car, &setup, 400, &[]).await;
                // Cover the next worker poll as well as immediate watch notifications.
                assert!(timeout(Duration::from_millis(1_150), f.car.read_u8()).await.is_err());
            }
            500 => {
                reply(&mut f.car, &setup, 500, &[]).await;
                let teardown = read(&mut f.car).await;
                assert!(teardown.first_line.starts_with("TEARDOWN "));
                assert_eq!(teardown.body, stream_body(AUX, Some(conn)));
                assert!(commands.handle("showUI", &show));
                // An idless ACK cannot release the UUID after an ambiguous SETUP.
                reply(&mut f.car, &teardown, 200, &[]).await;
                let retry = read(&mut f.car).await;
                assert!(retry.first_line.starts_with("TEARDOWN "));
                assert_eq!(retry.body, teardown.body);
            }
            _ => unreachable!(),
        }
        drop(commands);
        timeout(limit, workers.pop().unwrap()).await.unwrap().unwrap();
    }

    #[tokio::test]
    async fn idc23_early_and_boundary_root_show_keep_one_encoder_and_decoder() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, net::TcpListener, time::timeout};
        const STAGE: &str = "fc507e30-80a7-4fa4-9ff0-de15941b6641";
        static OPENS: AtomicU64 = AtomicU64::new(0);
        struct LiveMap;
        impl MapSource for LiveMap {
            fn sample(&self, request: Sample) -> Option<Vec<u8>> {
                Some(if matches!(request, Sample::Next(false, _)) {
                    vec![0,0,0,1,0x41,0x80]
                } else { DECLARED_SAMPLE.to_vec() })
            }
        }
        #[derive(Clone, Copy, PartialEq)]
        enum Show { BeforeAttach, DuringSetup, DuringProbeWrite }
        for phase in [Show::BeforeAttach, Show::DuringSetup, Show::DuringProbeWrite] {
            let region = [640,80,560,580];
            let mut panels = vec![idc23_panel(1,STAGE,1280,720,region,region),display(110,MAIN),
                idc23_panel(1,AUX,96,72,[0,0,96,72],[4,2,88,64])];
            if phase == Show::DuringSetup { panels.reverse(); }
            let info = Value::dict(vec![("model",Value::str("IDC23-F78-BMW-26-11")),("displays",Value::array(panels))]);
            let (mut f, info, _main, _peer) = fixture_with_info(info, MAIN, Offer::AwaitingDisplays).await;
            f.session.params.pipeline.lock().control_ready = true;
            let since = Instant::now();
            let ingress = f.session.control.cluster_ingress();
            ingress.configure_views(f.session.control.cluster_display.get().unwrap());
            if phase == Show::BeforeAttach {
                ingress.queue("showUI",&command(AUX,INSTRUMENT_ROOT),Instant::now(),|| true);
                ingress.queue("showUI",&command(STAGE,MAP_URL),Instant::now(),|| true);
            }
            let mut workers = Vec::new();
            OPENS.store(0, Ordering::Release);
            let commands = Commands::with_source_since(&info,&accepted_alt_screen(),f.session.clone(),since,&mut workers,
                |_| true, |d,_,_| {
                    assert_eq!(d.uuid,AUX);
                    assert_eq!(d.safe,[4,2,88,64]);
                    OPENS.fetch_add(1,Ordering::AcqRel);
                    Some(LiveMap)
                },ready_map,None);
            let limit = Duration::from_secs(3);
            if phase != Show::BeforeAttach {
                let hint = timeout(limit,read(&mut f.car)).await.unwrap();
                assert_eq!(bplist::parse(&hint.body).unwrap().get("type").and_then(Value::as_str), Some("suggestUI"));
                reply(&mut f.car,&hint,200,&[]).await;
            }
            let setup = timeout(limit,read(&mut f.car)).await.unwrap();
            assert!(setup.first_line.starts_with("SETUP "));
            let body = bplist::parse(&setup.body).unwrap();
            let stream = setup_stream::select(&body,111,false).unwrap();
            assert_eq!(stream.get("uuid").and_then(Value::as_str),Some(AUX));
            let conn = stream.get("streamConnectionID").and_then(Value::as_int).unwrap();
            let video = TcpListener::bind("127.0.0.1:0").await.unwrap();
            if phase == Show::DuringSetup { assert!(commands.handle("showUI",&command(AUX,INSTRUMENT_ROOT))); }
            reply(&mut f.car,&setup,200,&instrument_allocation(AUX,conn,&video)).await;
            let (mut socket,_) = timeout(limit,video.accept()).await.unwrap().unwrap();
            let key = airplay::stream_key(f.session.shared.as_ref().unwrap(),conn as u64);
            for (index, opcode) in [1,0,0].into_iter().enumerate() {
                let mut header = [0;128];
                timeout(limit,socket.read_exact(&mut header)).await.unwrap().unwrap();
                if phase == Show::DuringProbeWrite && index == 0 {
                    assert!(commands.handle("showUI",&command(AUX,INSTRUMENT_ROOT)));
                    assert!(commands.handle("showUI",&command(AUX,INSTRUMENT_ROOT)));
                }
                assert_eq!(header[4],opcode);
                let mut data = vec![0;u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];
                timeout(limit,socket.read_exact(&mut data)).await.unwrap().unwrap();
                if opcode == 0 {
                    let plain = crate::crypto::chacha_open(&key,&crate::crypto::nonce64((index-1) as u64),&data,&header).unwrap();
                    assert_eq!(plain[4]&31, if index == 1 {5} else {1});
                }
            }
            assert_eq!(OPENS.load(Ordering::Acquire),1);
            assert!(commands.handle("stopUI",&command(AUX,"")));
            let teardown = timeout(limit,read(&mut f.car)).await.unwrap();
            assert!(teardown.first_line.starts_with("TEARDOWN "));
            reply(&mut f.car,&teardown,200,&[]).await;
            drop(commands);
            timeout(limit,workers.pop().unwrap()).await.unwrap().unwrap();
        }
    }

    #[tokio::test]
    async fn initial_instruction_card_does_not_probe_even_with_an_advertised_map() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, time::timeout};
        for url in ["maps:/car/instrumentcluster/instructioncard",
                    "maps:/car/instrumentcluster/map?mapsPresentation=instructioncard"] {
            let mut info = startup_info(Some(url));
            let Value::Dict(fields) = &mut info else { unreachable!() };
            fields.push((Value::str("altScreenSuggestUIURLs"), Value::array(vec![Value::str(INSTRUMENT_ROOT)])));
            let (mut f, info, _main, _peer) = fixture_with_info(info, MAIN, Offer::AwaitingDisplays).await;
            f.session.params.pipeline.lock().control_ready = true;
            let mut workers = Vec::new();
            let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
                |_| true, |_, _, _| Some(FixtureMap), ready_map);
            let hint = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
            assert_eq!(bplist::parse(&hint.body).unwrap().get("type").and_then(Value::as_str), Some("suggestUI"));
            reply(&mut f.car, &hint, 200, &[]).await;
            assert!(timeout(Duration::from_millis(500), f.car.read_u8()).await.is_err(),
                "a suggestion alone cannot replace the selected card");
            assert!(commands.handle("showUI", &command(AUX, INSTRUMENT_ROOT)));
            let setup = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
            assert!(setup.first_line.starts_with("SETUP "));
            reply(&mut f.car, &setup, 400, &[]).await;
            drop(commands);
            workers.pop().unwrap().await.unwrap();
        }
    }

    #[tokio::test]
    async fn generic_instrument_probes_after_setup_and_keeps_the_selected_allocation() {
        exercise_generic_probe(true, false).await;
    }

    #[tokio::test]
    async fn generic_instrument_retires_unselected_probe_after_timeout() {
        exercise_generic_probe(false, false).await;
    }

    #[tokio::test]
    async fn hcp3_empty_suggestions_probe_is_adopted_without_another_setup() {
        exercise_generic_probe(true, true).await;
    }

    #[tokio::test]
    async fn hcp3_unselected_probe_sends_one_idr_and_retires_without_rearming() {
        exercise_generic_probe(false, true).await;
    }

    fn hcp3_info() -> Value {
        Value::dict(vec![("altScreenSuggestUIURLs", Value::array(vec![])),
            ("displays", Value::array(vec![display(110, MAIN), Value::dict(vec![
                ("type", Value::int(111)), ("uuid", Value::str(AUX)),
                ("widthPixels", Value::int(64)), ("heightPixels", Value::int(48))])]))])
    }

    #[tokio::test]
    async fn hcp3_empty_list_is_scoped_and_an_early_stop_still_allows_a_later_show() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, time::timeout};
        for (profile, desktop, software, stopped) in [
            ("audi_hcp3", true, false, false), ("audi_hcp3", false, true, false),
            ("audi_mib3", false, false, false), ("generic", false, false, false),
            ("bmw_id9", false, false, false), ("audi_hcp3", false, false, true),
        ] {
            let (mut f, info, _main, _peer) = fixture_with_info(hcp3_info(), MAIN, Offer::AwaitingDisplays).await;
            let session = Arc::get_mut(&mut f.session).unwrap();
            session.params.head_unit_profile = profile.into();
            session.params.desktop_receiver = desktop;
            session.software_receiver = software;
            session.params.pipeline.lock().control_ready = true;
            let since = Instant::now();
            if stopped { session.control.cluster_ingress().queue("stopUI", &command(AUX, ""), since, || true); }
            let mut workers = Vec::new();
            let commands = Commands::with_source_since(&info, &accepted_alt_screen(), f.session.clone(), since,
                &mut workers, |_| true, |_, _, _| Some(FixtureMap), ready_map, None);
            assert!(timeout(Duration::from_millis(100), f.car.read_u8()).await.is_err(), "{profile}");
            if stopped {
                assert!(commands.handle("showUI", &command(AUX, MAP_URL)));
                let setup = read(&mut f.car).await;
                assert!(setup.first_line.starts_with("SETUP "));
                reply(&mut f.car, &setup, 403, &[]).await;
            }
            drop(commands);
            timeout(Duration::from_secs(2), workers.pop().unwrap()).await.unwrap().unwrap();
        }
    }

    #[test]
    fn a_failed_id_specific_check_returns_to_normal_cleanup_backoff() {
        let mut cleanup = Cleanup::new(RetiredStream::pending(true, 73, None, false), 0, Some(1), 1, 1);
        cleanup.awaiting_setup = true;
        let before = tokio::time::Instant::now();
        cleanup.failed(1, "rejected");
        assert!(!cleanup.awaiting_setup);
        assert_eq!(cleanup.deadline(2, Some(1), 1), Some(cleanup.retry_at));
        assert!(cleanup.retry_at >= before + Duration::from_millis(Cleanup::DELAYS_MS[0]));
    }

    #[test]
    fn strict_receiver_retry_uses_the_wire_rejection_time_not_worker_resumption() {
        let start = Instant::now();
        let received_at = start + Duration::from_millis(10);
        let failure = StreamError::SetupRejected { status: 403, received_at };
        assert_eq!(failure.retry_cutoff(start, true), received_at);
        assert_eq!(failure.retry_cutoff(start, false), start);
    }

    #[tokio::test]
    async fn ambiguous_late_setup_and_failed_teardown_back_off_before_retrying_only_the_old_id() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, time::timeout};
        let error = bplist::encode(&Value::dict(vec![("status", Value::int(17))]));
        for (hcp3, probe, status) in [(false, false, 503), (true, false, 408), (true, true, 400)] {
            let (mut f, _, _main, _peer) = fixture_with_live_main(false).await;
            f.session.params.pipeline.lock().control_ready = true;
            let mut panel = f.session.control.cluster_display.get().unwrap()[0].clone();
            panel.id9_dual_panel = !hcp3;
            let ingress = Arc::new(Ingress::default());
            ingress.configure_views(std::slice::from_ref(&panel));
            let since = Instant::now();
            if hcp3 && !probe {
                ingress.queue("stopUI", &command(AUX, ""), since, || true);
                for _ in 0..32 { ingress.queue("showUI", &command(MAIN, MAP_URL), since, || true); }
            }
            let rx = ingress.attach(AUX.into(), since, Request { hcp3_receiver: hcp3, ..Request::default() });
            let commands = Commands { ids: vec![AUX.into()], ingress: Some(ingress) };
            // Both a probe and an explicitly selected stream can be stopped mid-SETUP.
            let show = command(AUX, MAP_URL);
            if !probe { assert!(commands.handle("showUI", &show)); }
            let worker = tokio::spawn(run(vec![panel], f.session.clone(), rx,
                |_, _, _| Some(FixtureMap), ready_map, None, false));
            let setup = read(&mut f.car).await;
            assert!(setup.first_line.starts_with("SETUP "));
            let old = instrument_connection(&setup);
            assert!(commands.handle("stopUI", &command(AUX, "")));
            let mut stop = read(&mut f.car).await;
            assert!(stop.first_line.starts_with("TEARDOWN "));
            assert_eq!(stop.body, stream_body(AUX, Some(old)));
            if status == 503 {
                // Reselect while the last automatic attempt is in flight. A
                // late SETUP and an error on that attempt must not eat the wakeup.
                for _ in 0..Cleanup::DELAYS_MS.len() {
                    reply(&mut f.car, &stop, 200, &error).await;
                    stop = read(&mut f.car).await;
                    assert!(stop.first_line.starts_with("TEARDOWN "));
                    assert_eq!(stop.body, stream_body(AUX, Some(old)));
                }
            }
            for _ in 0..2 { assert!(commands.handle("showUI", &show)); }
            reply(&mut f.car, &setup, status, if status == 400 { &error } else { &[] }).await;
            reply(&mut f.car, &stop, 200, &error).await;
            assert!(timeout(Duration::from_millis(110), f.car.read_u8()).await.is_err(), "status={status}");
            let retry = read(&mut f.car).await;
            assert!(retry.first_line.starts_with("TEARDOWN "));
            assert_eq!(retry.body, stop.body);
            let proof = bplist::encode(&Value::dict(vec![("streamConnectionID", Value::int(old))]));
            reply(&mut f.car, &retry, 200, &proof).await;
            let next = read(&mut f.car).await;
            verify_reselected_map(&mut f, AUX, old, &next, &commands).await;
            drop(commands);
            timeout(Duration::from_secs(2), worker).await.unwrap().unwrap();
        }
    }

    #[tokio::test]
    async fn hcp3_late_server_error_cannot_free_a_reselected_slot_without_retirement_proof() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, time::timeout};
        let (mut f, info, _main, _peer) = fixture_with_info(hcp3_info(), MAIN, Offer::AwaitingDisplays).await;
        Arc::get_mut(&mut f.session).unwrap().params.head_unit_profile = "audi_hcp3".into();
        f.session.params.pipeline.lock().control_ready = true;
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(FixtureMap), ready_map);
        let probe = read(&mut f.car).await;
        let old = instrument_connection(&probe);
        assert!(commands.handle("stopUI", &command(AUX, "")));
        assert!(commands.handle("showUI", &command(AUX, MAP_URL)));
        let end = read(&mut f.car).await;
        assert!(end.first_line.starts_with("TEARDOWN "));
        assert_eq!(end.body, stream_body(AUX, Some(old)));
        reply(&mut f.car, &end, 200, &[]).await;
        assert!(timeout(Duration::from_millis(100), f.car.read_u8()).await.is_err());
        reply(&mut f.car, &probe, 503, &[]).await;
        let retry = read(&mut f.car).await;
        assert!(retry.first_line.starts_with("TEARDOWN "));
        assert_eq!(retry.body, end.body);
        let proof = bplist::encode(&Value::dict(vec![("streamConnectionID", Value::int(old))]));
        reply(&mut f.car, &retry, 200, &proof).await;
        let next = read(&mut f.car).await;
        verify_reselected_map(&mut f, AUX, old, &next, &commands).await;
        drop(commands);
        timeout(Duration::from_secs(2), workers.pop().unwrap()).await.unwrap().unwrap();
    }

    #[tokio::test]
    async fn hcp3_show_while_timeout_teardown_is_queued_reuses_the_probe() {
        exercise_hcp3_expiry(Hcp3Race::ShowBeforeWrite).await;
    }

    #[tokio::test]
    async fn hcp3_stop_then_show_while_timeout_teardown_is_queued_retires_only_the_old_probe() {
        exercise_hcp3_expiry(Hcp3Race::ReselectBeforeWrite).await;
    }

    #[tokio::test]
    async fn hcp3_show_after_timeout_write_waits_for_its_ack_and_ignores_inflight_duplicates() {
        exercise_hcp3_expiry(Hcp3Race::ShowAfterWrite).await;
    }

    #[tokio::test]
    async fn hcp3_listener_retirement_withdraws_the_queued_timeout_teardown() {
        exercise_hcp3_expiry(Hcp3Race::ListenerClosed).await;
    }

    #[derive(Clone, Copy)]
    enum Hcp3Race { ShowBeforeWrite, ReselectBeforeWrite, ShowAfterWrite, ListenerClosed }

    async fn exercise_hcp3_expiry(race: Hcp3Race) {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, net::TcpListener, time::timeout};
        let (mut f, info, _main, _peer) = fixture_with_info(hcp3_info(), MAIN, Offer::AwaitingDisplays).await;
        Arc::get_mut(&mut f.session).unwrap().params.head_unit_profile = "audi_hcp3".into();
        f.session.params.pipeline.lock().control_ready = true;
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(FixtureMap), ready_map);
        let setup = read(&mut f.car).await;
        let old = instrument_connection(&setup);
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        reply(&mut f.car, &setup, 200, &instrument_allocation(AUX, old, &listener)).await;
        let limit = Duration::from_secs(2);
        let (mut video, _) = timeout(limit, listener.accept()).await.unwrap().unwrap();
        for opcode in [1, 0] { assert_eq!(read_instrument_packet(&mut video).await.0[4], opcode); }

        // Advance only the idle timer. Observe CSeq assignment behind the writer
        // instead of guessing how close the reader is to the two-second boundary.
        let control = f.session.control.clone();
        let writer = control.hold_writer_for_test().await;
        let before = control.last_cseq_for_test();
        tokio::time::pause();
        tokio::time::advance(PROBE_IDLE_AFTER + Duration::from_millis(2)).await;
        tokio::time::resume();
        timeout(limit, async {
            while control.last_cseq_for_test() == before { tokio::task::yield_now().await; }
        }).await.expect("timeout TEARDOWN was not queued");
        if matches!(race, Hcp3Race::ListenerClosed) {
            drop(commands);
            timeout(limit, workers.pop().unwrap()).await.unwrap().unwrap();
            drop(writer);
            assert_eq!(timeout(limit, video.read(&mut [0])).await.unwrap().unwrap(), 0);
            assert!(timeout(Duration::from_millis(100), f.car.read_u8()).await.is_err());
            assert_eq!(current_main_connection(&f.session), Some(47));
            return;
        }
        let show = || {
            for _ in 0..2 { assert!(commands.handle("showUI", &command(AUX, MAP_URL))); }
        };
        if matches!(race, Hcp3Race::ReselectBeforeWrite) {
            assert!(commands.handle("stopUI", &command(AUX, "")));
        }
        if !matches!(race, Hcp3Race::ShowAfterWrite) { show(); }
        if matches!(race, Hcp3Race::ShowBeforeWrite) {
            // The event reader can grant the map without the control writer.
            assert_eq!(read_instrument_packet(&mut video).await.0[4], 0);
        }
        drop(writer);
        if matches!(race, Hcp3Race::ShowBeforeWrite) {
            assert!(timeout(Duration::from_millis(100), f.car.read_u8()).await.is_err());
            assert!(commands.handle("stopUI", &command(AUX, "")));
        }
        let end = read(&mut f.car).await;
        assert!(end.first_line.starts_with("TEARDOWN "));
        assert_eq!(end.body, stream_body(AUX, None));
        if matches!(race, Hcp3Race::ShowAfterWrite) { show(); }
        assert!(timeout(Duration::from_millis(100), f.car.read_u8()).await.is_err());
        reply(&mut f.car, &end, 200, &[]).await;
        if !matches!(race, Hcp3Race::ShowBeforeWrite) {
            assert_eq!(timeout(limit, video.read(&mut [0])).await.unwrap().unwrap(), 0);
            let next = read(&mut f.car).await;
            assert!(next.first_line.starts_with("SETUP "));
            assert_ne!(instrument_connection(&next), old);
            show();
            if matches!(race, Hcp3Race::ReselectBeforeWrite) {
                verify_reselected_map(&mut f, AUX, old, &next, &commands).await;
            } else {
                reply(&mut f.car, &next, 403, &[]).await;
                assert!(timeout(Duration::from_millis(150), f.car.read_u8()).await.is_err());
                show(); // An explicit request after the failure can still retry.
                let retry = read(&mut f.car).await;
                verify_reselected_map(&mut f, AUX, old, &retry, &commands).await;
            }
        }
        assert_eq!(current_main_connection(&f.session), Some(47));
        drop(commands);
        timeout(limit, workers.pop().unwrap()).await.unwrap().unwrap();
    }

    #[tokio::test]
    async fn hcp3_selection_during_the_post_wait_resample_never_writes_the_old_picture() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, net::TcpListener, time::timeout};
        static SCENE: AtomicU64 = AtomicU64::new(0);
        static SAMPLING: tokio::sync::Notify = tokio::sync::Notify::const_new();
        static RELEASE: AtomicBool = AtomicBool::new(false);
        struct Map;
        impl MapSource for Map {
            fn sample(&self, request: Sample) -> Option<Vec<u8>> {
                let mut frame = SAMPLE.to_vec();
                if let Sample::Next(true, options) = request {
                    if options == 0 && !RELEASE.load(Ordering::Acquire) {
                        SAMPLING.notify_one();
                        let end = Instant::now() + Duration::from_secs(4);
                        while !RELEASE.load(Ordering::Acquire) && Instant::now() < end {
                            std::thread::sleep(Duration::from_millis(2));
                        }
                    }
                    frame.push(0x40 | options);
                }
                Some(frame)
            }
        }
        for stop in [false, true] {
            SCENE.store(0, Ordering::Release);
            RELEASE.store(false, Ordering::Release);
            let (mut f, info, _main, _peer) = fixture_with_info(hcp3_info(), MAIN, Offer::AwaitingDisplays).await;
            Arc::get_mut(&mut f.session).unwrap().params.head_unit_profile = "audi_hcp3".into();
            f.session.params.pipeline.lock().control_ready = true;
            let mut workers = Vec::new();
            let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
                |_| true, |_, _, _| Some(Map), || MapStatus { scene: SCENE.load(Ordering::Acquire), ..ready_map() });
            let setup = read(&mut f.car).await;
            let id = instrument_connection(&setup);
            let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
            SCENE.store(1, Ordering::Release); // force a live replacement after the 500ms wait
            reply(&mut f.car, &setup, 200, &instrument_allocation(AUX, id, &listener)).await;
            let limit = Duration::from_secs(2);
            let (mut video, _) = timeout(limit, listener.accept()).await.unwrap().unwrap();
            timeout(limit, SAMPLING.notified()).await.unwrap();
            if stop { assert!(commands.handle("stopUI", &command(AUX, ""))); }
            for _ in 0..2 {
                assert!(commands.handle("showUI", &command(AUX, &format!("{MAP_URL}?showCompass=yes"))));
            }
            if stop {
                // The old sampler can still own the encoder, not the output.
                let end = read(&mut f.car).await;
                assert!(end.first_line.starts_with("TEARDOWN "));
                reply(&mut f.car, &end, 200, &[]).await;
                assert_eq!(timeout(limit, video.read(&mut [0])).await.unwrap().unwrap(), 0);
                assert!(timeout(Duration::from_millis(100), f.car.read_u8()).await.is_err());
                RELEASE.store(true, Ordering::Release);
                let next = read(&mut f.car).await;
                verify_reselected_map(&mut f, AUX, id, &next, &commands).await;
            } else {
                RELEASE.store(true, Ordering::Release);
                assert_eq!(read_instrument_packet(&mut video).await.0[4], 1);
                let (header, body) = read_instrument_packet(&mut video).await;
                assert_eq!(header[4], 0);
                let key = airplay::stream_key(f.session.shared.as_ref().unwrap(), id as u64);
                let frame = crate::crypto::chacha_open(&key, &crate::crypto::nonce64(0), &body, &header).unwrap();
                assert_eq!(frame.last(), Some(&0x41), "only the selected compass frame may start this stream");
                assert!(commands.handle("stopUI", &command(AUX, "")));
                let end = read(&mut f.car).await;
                assert!(end.first_line.starts_with("TEARDOWN "));
                reply(&mut f.car, &end, 200, &[]).await;
            }
            drop(commands);
            timeout(limit, workers.pop().unwrap()).await.unwrap().unwrap();
        }
    }

    #[tokio::test]
    async fn hcp3_stop_during_probe_wait_retires_only_the_instrument_without_video() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, net::TcpListener, time::timeout};
        let (mut f, info, _main, _peer) = fixture_with_info(hcp3_info(), MAIN, Offer::AwaitingDisplays).await;
        Arc::get_mut(&mut f.session).unwrap().params.head_unit_profile = "audi_hcp3".into();
        f.session.params.pipeline.lock().control_ready = true;
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(FixtureMap), ready_map);
        let setup = read(&mut f.car).await;
        assert!(setup.first_line.starts_with("SETUP "));
        let body = bplist::parse(&setup.body).unwrap();
        let stream = setup_stream::select(&body, 111, false).unwrap();
        let id = stream.get("streamConnectionID").and_then(Value::as_int).unwrap();
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        reply(&mut f.car, &setup, 200, &instrument_allocation(AUX, id, &listener)).await;
        let limit = Duration::from_secs(2);
        let (mut video, _) = timeout(limit, listener.accept()).await.unwrap().unwrap();
        assert!(commands.handle("stopUI", &command(AUX, "")));
        let end = read(&mut f.car).await;
        assert!(end.first_line.starts_with("TEARDOWN "));
        assert_eq!(end.body, stream_body(AUX, None));
        reply(&mut f.car, &end, 200, &[]).await;
        assert_eq!(timeout(limit, video.read(&mut [0])).await.unwrap().unwrap(), 0);
        assert_eq!(current_main_connection(&f.session), Some(47));
        drop(commands);
        timeout(limit, workers.pop().unwrap()).await.unwrap().unwrap();
    }

    async fn exercise_generic_probe(select: bool, hcp3: bool) {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, net::TcpListener, time::timeout};

        let (mut f, info, _main, _peer) = if hcp3 {
            fixture_with_info(hcp3_info(), MAIN, Offer::AwaitingDisplays).await
        } else { fixture_with_live_main(true).await };
        if hcp3 { Arc::get_mut(&mut f.session).unwrap().params.head_unit_profile = "audi_hcp3".into(); }
        f.session.params.pipeline.lock().control_ready = true;
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(FixtureMap), ready_map);
        if !hcp3 {
            let hint = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
            assert_eq!(bplist::parse(&hint.body).unwrap().get("type").and_then(Value::as_str), Some("suggestUI"));
            reply(&mut f.car, &hint, 200, &[]).await;
        }
        let setup = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
        assert!(setup.first_line.starts_with("SETUP "));
        let body = bplist::parse(&setup.body).unwrap();
        let instrument = setup_stream::select(&body, 111, false).unwrap();
        assert_eq!(instrument.get("uuid").and_then(Value::as_str), Some(AUX));
        let connection = instrument.get("streamConnectionID").and_then(Value::as_int).unwrap();
        let video = TcpListener::bind("127.0.0.1:0").await.unwrap();
        assert!(timeout(Duration::from_millis(100), video.accept()).await.is_err());
        let allocated = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("uuid", Value::str(AUX)), ("streamConnectionID", Value::int(connection)),
            ("dataPort", Value::int(i64::from(video.local_addr().unwrap().port()))),
        ])]))]));
        reply(&mut f.car, &setup, 200, &allocated).await;
        let (mut socket, _) = timeout(Duration::from_secs(2), video.accept()).await.unwrap().unwrap();
        assert!(timeout(Duration::from_millis(125), socket.read_u8()).await.is_err());

        for opcode in [1, 0] {
            let mut header = [0; 128];
            timeout(Duration::from_secs(2), socket.read_exact(&mut header)).await.unwrap().unwrap();
            assert_eq!(header[4], opcode);
            let mut bytes = vec![0; u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];
            timeout(Duration::from_secs(2), socket.read_exact(&mut bytes)).await.unwrap().unwrap();
            if opcode == 1 { assert_eq!(crate::h264::avcc_dimensions(&bytes), Some((64, 48))); }
        }

        if select {
            assert!(commands.handle("showUI", &command(AUX, MAP_URL)));
            if hcp3 { assert!(commands.handle("showUI", &command(AUX, MAP_URL))); }
            assert!(timeout(Duration::from_millis(150), f.car.read_u8()).await.is_err(), "showUI must not allocate a new stream");
            assert!(commands.handle("stopUI", &command(AUX, "")));
        } else {
            // read() has its own 2s timeout. Verify silence first, then read the retirement.
            assert!(timeout(Duration::from_secs(1), f.car.read_u8()).await.is_err());
        }
        let teardown = read(&mut f.car).await;
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        assert_eq!(teardown.body, stream_body(AUX, None));
        reply(&mut f.car, &teardown, 200, &[]).await;
        if hcp3 {
            if !select {
                assert_eq!(timeout(Duration::from_secs(2), socket.read(&mut [0])).await.unwrap().unwrap(), 0,
                    "without showUI the probe must stop after the first IDR");
            }
            assert!(timeout(Duration::from_millis(1100), f.car.read_u8()).await.is_err(),
                "an unselected or stopped HCP3 probe must not allocate again");
            assert_eq!(current_main_connection(&f.session), Some(47));
        }
        drop(commands);
        timeout(Duration::from_secs(2), workers.pop().unwrap()).await.unwrap().unwrap();
    }

    #[tokio::test]
    async fn instrument_probe_waits_for_prompt_show_after_setup_200() {
        exercise_instrument_probe(ProbeExit::PromptShow).await;
    }

    #[tokio::test]
    async fn instrument_probe_adopts_the_idr_when_show_arrives_during_its_write() {
        exercise_instrument_probe(ProbeExit::BoundaryShow).await;
    }

    #[tokio::test]
    async fn instrument_probe_updates_show_overlays_without_a_second_initial_idr() {
        exercise_instrument_probe(ProbeExit::BoundaryShowOptions).await;
        exercise_instrument_probe(ProbeExit::BoundaryFollowupOptions).await;
    }

    #[tokio::test]
    async fn instrument_probe_keeps_the_first_idr_when_show_follows_the_boundary_write() {
        exercise_instrument_probe(ProbeExit::BoundaryAfterWrite).await;
    }

    #[tokio::test]
    async fn instrument_probe_retires_without_video_when_stop_arrives_during_the_wait() {
        exercise_instrument_probe(ProbeExit::PromptStop).await;
    }

    #[tokio::test]
    async fn instrument_probe_releases_its_socket_on_disconnect_during_the_wait() {
        exercise_instrument_probe(ProbeExit::PromptDisconnect).await;
    }

    #[tokio::test]
    async fn bmw_idle_probe_keeps_one_allocation_and_resumes_with_live_idr() {
        exercise_instrument_probe(ProbeExit::TimeoutShow).await;
        exercise_instrument_probe(ProbeExit::IdleShow).await;
        exercise_instrument_probe(ProbeExit::IdleQueuedHint).await;
        exercise_instrument_probe(ProbeExit::IdleBorrowShow).await;
    }

    #[tokio::test]
    async fn bmw_idle_probe_stops_or_disconnects_before_show_ui() {
        exercise_instrument_probe(ProbeExit::IdleStop).await;
        exercise_instrument_probe(ProbeExit::IdleBorrowStop).await;
        exercise_instrument_probe(ProbeExit::IdleReselected).await;
        exercise_instrument_probe(ProbeExit::IdleQueuedDisconnect).await;
        exercise_instrument_probe(ProbeExit::IdleVideoEof).await;
    }

    #[tokio::test]
    async fn bmw_idle_probe_stays_quiet_until_disconnect_after_long_wait() {
        // Advancing Tokio time changes its offset from RTSP's monotonic timestamps.
        // Keep subsequent SETUP deadlines on a separate runtime.
        exercise_instrument_probe(ProbeExit::IdleDisconnect).await;
    }

    #[tokio::test]
    async fn instrument_probe_continues_on_the_same_socket_until_stop_ui() {
        exercise_instrument_probe(ProbeExit::Stop).await;
        exercise_instrument_probe(ProbeExit::ShowDuringProbeSetup).await;
        exercise_instrument_probe(ProbeExit::LateReplyAfterEarlyShow).await;
        exercise_instrument_probe(ProbeExit::StopDuringLateProbeSetup).await;
    }

    #[tokio::test]
    async fn delayed_probe_socket_failure_retries_the_same_show_once_after_retirement() {
        exercise_instrument_probe(ProbeExit::FailedSocketAfterLateProbeSetup).await;
    }

    #[tokio::test]
    async fn matching_setup_ack_just_before_the_show_deadline_leaves_time_on_the_same_stream() {
        let (f, _, _main, _peer) = fixture_with_live_main_display(true, BMW_IC_UUID, Offer::BmwInstrument).await;
        let display = &f.session.control.cluster_display.get().unwrap()[0];
        let shown_at = Instant::now();
        let ack_at = shown_at + BMW_FIRST_IDR_WINDOW - Duration::from_millis(1);
        let origin = ProbeOrigin { main: 1, display_index: 0, selection: 0, show_revision: 0 };
        let mut show = Request { display_index: Some(0), show_revision: 1, grant_since: Some(shown_at),
            grant: Some(Arc::new(AtomicBool::new(true))), ..Request::default() };
        assert_eq!(origin.first_idr_after_probe_work(&show, display, ack_at), Some(ack_at + BMW_FIRST_IDR_WINDOW));
        show.selection += 1;
        assert_eq!(origin.first_idr_after_probe_work(&show, display, ack_at), None);
    }

    #[tokio::test]
    async fn instrument_probe_refreshes_after_card_and_route_changes_on_the_same_socket() {
        exercise_instrument_probe(ProbeExit::Refresh).await;
        exercise_instrument_probe(ProbeExit::EarlyShowRefresh).await;
        exercise_instrument_probe(ProbeExit::EarlyShowRebindBeforeReply).await;
        exercise_instrument_probe(ProbeExit::EarlyShowRebindDuringConnect).await;
    }

    #[tokio::test]
    async fn instrument_probe_uses_declared_canvas_and_safe_area_before_and_after_show() {
        exercise_instrument_probe(ProbeExit::DeclaredCanvas).await;
    }

    #[tokio::test]
    async fn instrument_probe_resamples_two_layout_changes_before_its_first_setup() {
        use crate::screen_resource::tests::{read, reply};
        use std::sync::atomic::AtomicUsize;
        use tokio::time::timeout;

        static OPENS: AtomicUsize = AtomicUsize::new(0);
        static SELECTION: parking_lot::Mutex<Option<watch::Sender<Request>>> =
            parking_lot::Mutex::new(None);
        let (mut f, _, _main, _peer) = fixture_with_live_main_display(true, BMW_IC_UUID, Offer::BmwInstrument).await;
        Arc::get_mut(&mut f.session).unwrap().software_receiver = false;
        f.session.params.pipeline.lock().control_ready = true;
        let displays = f.session.control.cluster_display.get().unwrap().clone();
        let mut presentation = Presentation::from_display(&displays[0]);
        presentation.map_night = Some(false);
        let (selection, rx) = watch::channel(Request {
            presentations: vec![(BMW_IC_UUID.into(), presentation)],
            ..Request::default()
        });
        *SELECTION.lock() = Some(selection.clone());
        let open = |_: &Display, _, _| {
            let index = OPENS.fetch_add(1, Ordering::AcqRel);
            if index < 2 {
                SELECTION.lock().as_ref().unwrap().send_modify(|request| {
                    let current = &mut request.presentations[0].1;
                    current.map_night = Some(index == 0);
                });
            }
            Some(FixtureMap)
        };
        let worker = tokio::spawn(run(displays, f.session.clone(), rx, open, ready_map, None, true));
        let hint = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
        reply(&mut f.car, &hint, 200, &[]).await;

        let setup = timeout(Duration::from_secs(5), async {
            // The two discarded samples each retain the one-second cooldown.
            // Wait for the first byte before using the fixture's shorter message-read timeout.
            assert_eq!(f.car.peek(&mut [0]).await.unwrap(), 1);
            read(&mut f.car).await
        }).await
            .expect("neither obsolete layout should spend a protocol attempt");
        assert!(setup.first_line.starts_with("SETUP "));
        assert_eq!(OPENS.load(Ordering::Acquire), 3);
        reply(&mut f.car, &setup, 503, &[]).await;
        SELECTION.lock().take();
        drop(selection);
        timeout(Duration::from_secs(2), worker).await.unwrap().unwrap();
    }

    #[tokio::test]
    async fn instrument_probe_refreshes_a_layout_change_on_the_confirmed_stream() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, net::TcpListener, time::timeout};

        for stopped in [false, true] {
            let (mut f, _, _main, _peer) = fixture_with_live_main_display(true, BMW_IC_UUID, Offer::BmwInstrument).await;
            Arc::get_mut(&mut f.session).unwrap().software_receiver = false;
            f.session.params.pipeline.lock().control_ready = true;
            let displays = f.session.control.cluster_display.get().unwrap().clone();
            let mut presentation = Presentation::from_display(&displays[0]);
            let (selection, rx) = watch::channel(Request::default());
            let worker = tokio::spawn(run(displays, f.session.clone(), rx, |_, _, _| Some(FixtureMap), ready_map, None, true));
            let hint = read(&mut f.car).await;
            reply(&mut f.car, &hint, 200, &[]).await;
            let setup = read(&mut f.car).await;
            assert!(setup.first_line.starts_with("SETUP "));
            let connection_id = |body: &[u8]| {
                setup_stream::select(&bplist::parse(body).unwrap(), 111, false).unwrap()
                    .get("streamConnectionID").and_then(Value::as_int).unwrap()
            };
            let video = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let reply_body = |connection| bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
                ("type", Value::int(111)), ("uuid", Value::str(BMW_IC_UUID)),
                ("streamConnectionID", Value::int(connection)),
                ("dataPort", Value::int(i64::from(video.local_addr().unwrap().port()))),
            ])]))]));
            let first = connection_id(&setup.body);
            presentation.map_night = Some(true);
            selection.send_modify(|request| request.presentations.push((BMW_IC_UUID.into(), presentation)));
            reply(&mut f.car, &setup, 200, &reply_body(first)).await;

            let (mut socket, _) = timeout(Duration::from_secs(2), video.accept()).await.unwrap().unwrap();
            if stopped {
                selection.send_modify(|request| request.selection += 1);
                let teardown = timeout(Duration::from_secs(1), read(&mut f.car)).await.unwrap();
                assert!(teardown.first_line.starts_with("TEARDOWN "));
                reply(&mut f.car, &teardown, 200, &[]).await;
                assert_eq!(timeout(Duration::from_secs(1), socket.read(&mut [0])).await.unwrap().unwrap(), 0);
            } else {
                for opcode in [1, 0] {
                    let mut header = [0; 128];
                    timeout(Duration::from_secs(2), socket.read_exact(&mut header)).await.unwrap().unwrap();
                    assert_eq!(header[4], opcode);
                    let mut body = vec![0; u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];
                    timeout(Duration::from_secs(2), socket.read_exact(&mut body)).await.unwrap().unwrap();
                }
                assert!(timeout(Duration::from_millis(150), f.car.read_u8()).await.is_err());
                selection.send_modify(|request| request.selection += 1);
                let teardown = timeout(Duration::from_secs(1), read(&mut f.car)).await.unwrap();
                assert!(teardown.first_line.starts_with("TEARDOWN "));
                reply(&mut f.car, &teardown, 200, &[]).await;
            }
            drop(selection);
            timeout(Duration::from_secs(2), worker).await.unwrap().unwrap();
        }
    }

    #[tokio::test]
    async fn instrument_probe_retires_before_using_a_replacement_card() {
        exercise_instrument_probe(ProbeExit::CardChanged).await;
    }

    #[tokio::test]
    async fn instrument_probe_retires_after_coalesced_stop_and_show() {
        exercise_instrument_probe(ProbeExit::Reselected).await;
    }

    #[tokio::test]
    async fn instrument_probe_releases_the_continued_socket_when_control_closes() {
        exercise_instrument_probe(ProbeExit::Disconnect).await;
    }

    #[tokio::test]
    async fn instrument_probe_releases_the_encoder_while_its_setup_is_pending() {
        exercise_instrument_probe_setup_handoff(false).await;
    }

    #[tokio::test]
    async fn instrument_probe_handoff_accepts_correlated_retirement_before_setup_reply() {
        exercise_instrument_probe_setup_handoff(true).await;
    }

    async fn exercise_instrument_probe_setup_handoff(correlated_ack: bool) {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, net::TcpListener, time::timeout};

        static CORRELATED_ENCODER_IN_USE: AtomicBool = AtomicBool::new(false);
        static UNCORRELATED_ENCODER_IN_USE: AtomicBool = AtomicBool::new(false);
        struct ProbeMap(&'static AtomicBool);
        impl MapSource for ProbeMap {
            fn sample(&self, _: Sample) -> Option<Vec<u8>> { Some(SAMPLE.to_vec()) }
        }
        impl Drop for ProbeMap {
            fn drop(&mut self) { self.0.store(false, Ordering::Release); }
        }

        let (mut f, _, _main, _peer) = fixture_with_live_main_display(true, BMW_IC_UUID, Offer::BmwInstrument).await;
        Arc::get_mut(&mut f.session).unwrap().software_receiver = false;
        f.session.params.pipeline.lock().control_ready = true;
        let displays = f.session.control.cluster_display.get().unwrap().clone();
        let (selection, rx) = watch::channel(Request::default());
        let in_use = if correlated_ack { &CORRELATED_ENCODER_IN_USE } else { &UNCORRELATED_ENCODER_IN_USE };
        fn open(in_use: &'static AtomicBool) -> Option<ProbeMap> {
            assert!(!in_use.swap(true, Ordering::AcqRel));
            Some(ProbeMap(in_use))
        }
        let open_source: fn(&Display, u64, u64) -> Option<ProbeMap> = if correlated_ack { |_, _, _| open(&CORRELATED_ENCODER_IN_USE) }
            else { |_, _, _| open(&UNCORRELATED_ENCODER_IN_USE) };
        let worker = tokio::spawn(run(displays, f.session.clone(), rx, open_source, ready_map, None, true));
        let hint = read(&mut f.car).await;
        reply(&mut f.car, &hint, 200, &[]).await;
        let probe = read(&mut f.car).await;
        assert!(probe.first_line.starts_with("SETUP "));
        assert!(in_use.load(Ordering::Acquire));
        selection.send_modify(|request| {
            request.display_index = Some(0);
            request.grant = Some(Arc::new(AtomicBool::new(true)));
            request.grant_since = Some(Instant::now());
            request.selection = 1;
            request.show_revision = 1;
        });
        timeout(Duration::from_millis(500), async {
            while in_use.load(Ordering::Acquire) { tokio::task::yield_now().await; }
        }).await.expect("receiver showUI should release the probe encoder before its SETUP response");

        let body = bplist::parse(&probe.body).unwrap();
        let old_connection = setup_stream::select(&body, 111, false).unwrap()
            .get("streamConnectionID").and_then(Value::as_int).unwrap();
        let early_teardown = timeout(Duration::from_millis(750), read(&mut f.car)).await.unwrap();
        assert!(early_teardown.first_line.starts_with("TEARDOWN "));
        let body = bplist::parse(&early_teardown.body).unwrap();
        let stream = setup_stream::select(&body, 111, false).unwrap();
        assert_eq!(stream.get("streamConnectionID").and_then(Value::as_int), Some(old_connection));
        if correlated_ack {
            let retired = bplist::encode(&Value::dict(vec![
                ("streamConnectionID", Value::int(old_connection)), ("status", Value::int(0)),
            ]));
            reply(&mut f.car, &early_teardown, 200, &retired).await;
        } else {
            reply(&mut f.car, &early_teardown, 200, &[]).await;
            assert!(timeout(Duration::from_millis(100), f.car.read_u8()).await.is_err(),
                "a TEARDOWN ACK without the connection ID must keep the UUID reserved");

            let video = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let allocated = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
                ("type", Value::int(111)), ("uuid", Value::str(BMW_IC_UUID)),
                ("streamConnectionID", Value::int(old_connection)),
                ("dataPort", Value::int(i64::from(video.local_addr().unwrap().port()))),
            ])]))]));
            reply(&mut f.car, &probe, 200, &allocated).await;
            let teardown = timeout(Duration::from_millis(750), read(&mut f.car)).await.unwrap();
            assert!(teardown.first_line.starts_with("TEARDOWN "));
            assert!(timeout(Duration::from_millis(100), video.accept()).await.is_err());
            assert!(timeout(Duration::from_millis(100), f.car.read_u8()).await.is_err(),
                "formal SETUP must wait for retirement of the probe allocation");
            reply(&mut f.car, &teardown, 200, &[]).await;
        }
        let formal = timeout(Duration::from_millis(750), read(&mut f.car)).await.unwrap();
        assert!(formal.first_line.starts_with("SETUP "));
        let body = bplist::parse(&formal.body).unwrap();
        let stream = setup_stream::select(&body, 111, false).unwrap();
        assert_ne!(stream.get("streamConnectionID").and_then(Value::as_int), Some(old_connection));
        reply(&mut f.car, &formal, 503, &[]).await;
        drop(selection);
        timeout(Duration::from_secs(2), worker).await.unwrap().unwrap();
    }

    #[tokio::test]
    async fn instrument_probe_late_rejection_releases_the_reservation_after_a_teardown_miss() {
        exercise_late_instrument_probe_rejection(true).await;
    }

    #[tokio::test]
    async fn instrument_probe_rejection_cancels_the_teardown_reply_wait() {
        exercise_late_instrument_probe_rejection(false).await;
    }

    async fn exercise_late_instrument_probe_rejection(expired_show: bool) {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, time::timeout};
        let (mut f, _, _main, _peer) = fixture_with_live_main_display(true, BMW_IC_UUID, Offer::BmwInstrument).await;
        Arc::get_mut(&mut f.session).unwrap().software_receiver = false;
        f.session.params.pipeline.lock().control_ready = true;
        let displays = f.session.control.cluster_display.get().unwrap().clone();
        let (selection, rx) = watch::channel(Request::default());
        let worker = tokio::spawn(run(displays, f.session.clone(), rx, |_, _, _| Some(FixtureMap), ready_map, None, true));
        let hint = read(&mut f.car).await;
        reply(&mut f.car, &hint, 200, &[]).await;
        let probe = read(&mut f.car).await;
        assert!(probe.first_line.starts_with("SETUP "));
        selection.send_modify(|request| {
            request.display_index = Some(0);
            request.grant = Some(Arc::new(AtomicBool::new(true)));
            request.grant_since = Some(Instant::now() - if expired_show { BMW_FIRST_IDR_WINDOW } else { Duration::ZERO });
            request.selection = 1;
            request.show_revision = 1;
        });
        let teardown = timeout(Duration::from_millis(750), read(&mut f.car)).await.unwrap();
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        if expired_show {
            reply(&mut f.car, &teardown, 404, &[]).await;
        }
        reply(&mut f.car, &probe, 503, &[]).await;
        if expired_show {
            assert!(timeout(Duration::from_millis(100), f.car.read_u8()).await.is_err(),
                "waiting for the receiver does not restart the original first-frame window");
            selection.send_modify(|request| assert!(request.request_first_idr_recovery(Instant::now())));
        }
        let formal = timeout(Duration::from_millis(750), read(&mut f.car)).await.unwrap();
        assert!(formal.first_line.starts_with("SETUP "), "{}", formal.first_line);
        reply(&mut f.car, &formal, 503, &[]).await;
        drop(selection);
        timeout(Duration::from_secs(2), worker).await.unwrap().unwrap();
    }

    #[tokio::test]
    async fn instrument_probe_releases_encoder_before_the_formal_first_frame_window() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::io::AsyncReadExt;
        use tokio::time::timeout;
        static SAMPLING: AtomicBool = AtomicBool::new(false);
        static SAMPLING_DONE: AtomicBool = AtomicBool::new(false);
        struct ProbeMap(bool);
        impl MapSource for ProbeMap {
            fn sample(&self, _: Sample) -> Option<Vec<u8>> {
                if self.0 {
                    SAMPLING.store(true, Ordering::Release);
                    std::thread::sleep(Duration::from_secs(2));
                    SAMPLING_DONE.store(true, Ordering::Release);
                }
                Some(SAMPLE.to_vec())
            }
        }
        let (mut f, _, _main, _peer) = fixture_with_live_main_display(true, BMW_IC_UUID, Offer::BmwInstrument).await;
        Arc::get_mut(&mut f.session).unwrap().software_receiver = false;
        f.session.params.pipeline.lock().control_ready = true;
        let displays = f.session.control.cluster_display.get().unwrap().clone();
        let (selection, rx) = watch::channel(Request::default());
        let worker = tokio::spawn(run(displays, f.session.clone(), rx, |_, _, _| {
            let probe = !SAMPLING.load(Ordering::Acquire);
            if !probe { assert!(SAMPLING_DONE.load(Ordering::Acquire), "formal encoder overlaps the probe"); }
            Some(ProbeMap(probe))
        }, ready_map, None, true));
        let hint = read(&mut f.car).await;
        reply(&mut f.car, &hint, 200, &[]).await;
        timeout(Duration::from_secs(1), async {
            while !SAMPLING.load(Ordering::Acquire) { tokio::task::yield_now().await; }
        }).await.unwrap();
        selection.send_modify(|request| {
            request.display_index = Some(0);
            request.grant = Some(Arc::new(AtomicBool::new(true)));
            request.grant_since = Some(Instant::now() - Duration::from_millis(2_950));
            request.selection = 1;
            request.show_revision = 1;
        });
        assert!(timeout(Duration::from_millis(300), f.car.read_u8()).await.is_err());
        let setup = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
        assert!(setup.first_line.starts_with("SETUP "));
        reply(&mut f.car, &setup, 503, &[]).await;
        drop(selection);
        timeout(Duration::from_secs(2), worker).await.unwrap().unwrap();
    }

    #[tokio::test]
    async fn instrument_probe_resamples_old_guidance_or_expired_samples_on_the_original_connection() {
        exercise_stale_instrument_probe(true).await;
        exercise_stale_instrument_probe(false).await;
    }

    async fn exercise_stale_instrument_probe(change_guidance: bool) {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, net::TcpListener, time::timeout};
        struct MarkedMap;
        impl MapSource for MarkedMap {
            fn sample(&self, kind: Sample) -> Option<Vec<u8>> {
                let marker = if matches!(kind, Sample::First(_)) { 1 } else { 2 };
                Some([SAMPLE, &[marker]].concat())
            }
        }
        static GUIDANCE: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(1);
        GUIDANCE.store(1, Ordering::Release);
        let (mut f, _, _main, _peer) = fixture_with_live_main_display(true, BMW_IC_UUID, Offer::BmwInstrument).await;
        Arc::get_mut(&mut f.session).unwrap().software_receiver = false;
        f.session.params.pipeline.lock().control_ready = true;
        let displays = f.session.control.cluster_display.get().unwrap().clone();
        let (selection, rx) = watch::channel(Request::default());
        let worker = tokio::spawn(run(displays, f.session.clone(), rx, |_, _, _| Some(MarkedMap),
            || MapStatus { guidance: GUIDANCE.load(Ordering::Acquire), ..ready_map() }, None, true));
        let hint = read(&mut f.car).await;
        reply(&mut f.car, &hint, 200, &[]).await;
        let setup = read(&mut f.car).await;
        let body = bplist::parse(&setup.body).unwrap();
        let connection = setup_stream::select(&body, 111, false).unwrap()
            .get("streamConnectionID").and_then(Value::as_int).unwrap();
        let video = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let allocated = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("uuid", Value::str(BMW_IC_UUID)),
            ("streamConnectionID", Value::int(connection)),
            ("dataPort", Value::int(i64::from(video.local_addr().unwrap().port()))),
        ])]))]));
        if change_guidance { GUIDANCE.store(2, Ordering::Release); }
        else { tokio::time::sleep(Duration::from_millis(1_100)).await; }
        reply(&mut f.car, &setup, 200, &allocated).await;
        let (mut socket, _) = timeout(Duration::from_secs(2), video.accept()).await.unwrap().unwrap();
        assert!(timeout(Duration::from_millis(125), socket.read_u8()).await.is_err());
        let key = airplay::stream_key(f.session.shared.as_ref().unwrap(), connection as u64);
        for opcode in [1, 0] {
            let mut header = [0; 128];
            timeout(Duration::from_secs(2), socket.read_exact(&mut header)).await.unwrap().unwrap();
            assert_eq!(header[4], opcode);
            let mut payload = vec![0; u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];
            timeout(Duration::from_secs(2), socket.read_exact(&mut payload)).await.unwrap().unwrap();
            if opcode == 0 {
                let decoded = crate::crypto::chacha_open(&key, &crate::crypto::nonce64(0), &payload, &header).unwrap();
                assert_eq!(decoded.last(), Some(&2), "the acknowledged stream must send the refreshed IDR");
            }
        }
        assert!(timeout(Duration::from_millis(150), f.car.read_u8()).await.is_err());
        selection.send_modify(|request| request.selection += 1);
        let teardown = timeout(Duration::from_secs(1), read(&mut f.car)).await.unwrap();
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        reply(&mut f.car, &teardown, 200, &[]).await;
        drop(selection);
        timeout(Duration::from_secs(2), worker).await.unwrap().unwrap();
    }

    #[tokio::test]
    async fn bmw_carwith_cold_probe_refreshes_before_the_only_setup_without_reopening() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, time::timeout};
        static OPENS: AtomicUsize = AtomicUsize::new(0);
        static REFRESHES: AtomicUsize = AtomicUsize::new(0);
        struct ColdMap;
        impl MapSource for ColdMap {
            fn carwith_amap(&self) -> bool { true }
            fn sample(&self, request: Sample) -> Option<Vec<u8>> {
                match request {
                    Sample::First(_) => std::thread::sleep(Duration::from_millis(1010)),
                    Sample::Next(true, 0) => { REFRESHES.fetch_add(1, Ordering::SeqCst); }
                    _ => panic!("only a fresh IDR can replace an expired probe"),
                }
                Some(SAMPLE.to_vec())
            }
        }
        let (mut f, _, _main, _peer) = fixture_with_live_main_display(true, BMW_IC_UUID, Offer::BmwInstrument).await;
        Arc::get_mut(&mut f.session).unwrap().params.head_unit_profile = "bmw_id85".into();
        f.session.params.pipeline.lock().control_ready = true;
        let displays = f.session.control.cluster_display.get().unwrap().clone();
        let (selection, rx) = watch::channel(Request::default());
        let worker = tokio::spawn(run(displays, f.session.clone(), rx, |_, _, _| {
            OPENS.fetch_add(1, Ordering::SeqCst);
            Some(ColdMap)
        }, ready_map, None, true));
        let hint = timeout(Duration::from_secs(3), read(&mut f.car)).await.unwrap();
        assert_eq!(bplist::parse(&hint.body).unwrap().get("type").and_then(Value::as_str), Some("suggestUI"));
        reply(&mut f.car, &hint, 200, &[]).await;
        let setup = timeout(Duration::from_secs(4), read(&mut f.car)).await.unwrap();
        assert!(setup.first_line.starts_with("SETUP "));
        assert_eq!(OPENS.load(Ordering::SeqCst), 1);
        assert_eq!(REFRESHES.load(Ordering::SeqCst), 1);
        reply(&mut f.car, &setup, 503, &[]).await;
        assert!(timeout(Duration::from_millis(1200), f.car.read_u8()).await.is_err());
        assert_eq!(OPENS.load(Ordering::SeqCst), 1);
        drop(selection);
        timeout(Duration::from_secs(2), worker).await.unwrap().unwrap();
    }

    #[tokio::test]
    async fn bmw_show_during_carwith_probe_resample_waits_for_one_formal_setup() {
        exercise_carwith_resample(false).await;
        exercise_carwith_resample(true).await;
    }

    async fn exercise_carwith_resample(stop_after_setup: bool) {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, net::TcpListener, time::timeout};
        static REFRESH: tokio::sync::Notify = tokio::sync::Notify::const_new();
        static RELEASE: AtomicBool = AtomicBool::new(false);
        static OPENS: AtomicUsize = AtomicUsize::new(0);
        static DROPPED: AtomicBool = AtomicBool::new(false);
        static COLD: AtomicBool = AtomicBool::new(false);
        static SCENE: AtomicU64 = AtomicU64::new(0);
        RELEASE.store(false, Ordering::Release);
        OPENS.store(0, Ordering::Release);
        DROPPED.store(false, Ordering::Release);
        COLD.store(!stop_after_setup, Ordering::Release);
        SCENE.store(0, Ordering::Release);
        struct Map(bool);
        impl Drop for Map {
            fn drop(&mut self) {
                if self.0 { DROPPED.store(true, Ordering::Release); }
            }
        }
        impl MapSource for Map {
            fn carwith_amap(&self) -> bool { true }
            fn sample(&self, request: Sample) -> Option<Vec<u8>> {
                match (self.0, request) {
                    (true, Sample::First(_)) => if COLD.load(Ordering::Acquire) {
                        std::thread::sleep(Duration::from_millis(1010));
                    },
                    (true, Sample::Next(true, 0)) => {
                        REFRESH.notify_one();
                        let end = Instant::now() + Duration::from_secs(4);
                        while !RELEASE.load(Ordering::Acquire) && Instant::now() < end {
                            std::thread::sleep(Duration::from_millis(2));
                        }
                    }
                    (false, Sample::First(_)) => assert!(DROPPED.load(Ordering::Acquire)),
                    _ => panic!("unexpected sample during showUI handoff"),
                }
                Some(SAMPLE.to_vec())
            }
        }
        let (mut f, _, _main, _peer) = fixture_with_live_main_display(true, BMW_IC_UUID, Offer::BmwInstrument).await;
        Arc::get_mut(&mut f.session).unwrap().params.head_unit_profile = "bmw_id85".into();
        f.session.params.pipeline.lock().control_ready = true;
        let displays = f.session.control.cluster_display.get().unwrap().clone();
        let (selection, rx) = watch::channel(Request::default());
        let worker = tokio::spawn(run(displays, f.session.clone(), rx, |_, _, _|
            Some(Map(OPENS.fetch_add(1, Ordering::SeqCst) == 0)),
            || MapStatus { scene: SCENE.load(Ordering::Acquire), ..ready_map() }, None, true));
        let hint = timeout(Duration::from_secs(3), read(&mut f.car)).await.unwrap();
        reply(&mut f.car, &hint, 200, &[]).await;
        let old_socket = if stop_after_setup {
            let setup = timeout(Duration::from_secs(3), read(&mut f.car)).await.unwrap();
            assert!(setup.first_line.starts_with("SETUP "));
            let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let allocated = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
                ("type", Value::int(111)), ("uuid", Value::str(BMW_IC_UUID)),
                ("dataPort", Value::int(listener.local_addr().unwrap().port().into())),
            ])]))]));
            // Force a live resample on the allocated socket after the show wait.
            SCENE.store(1, Ordering::Release);
            reply(&mut f.car, &setup, 200, &allocated).await;
            Some(timeout(Duration::from_secs(2), listener.accept()).await.unwrap().unwrap().0)
        } else { None };
        timeout(Duration::from_secs(5), REFRESH.notified()).await.unwrap();
        selection.send_modify(|request| {
            let show = Selection { received_at: Instant::now(), map_options: Some(0), stop_ui: false };
            assert!(show.apply_to_display(0, request));
            assert!(!(Selection { received_at: show.received_at + Duration::from_millis(1), ..show })
                .apply_to_display(0, request));
            if stop_after_setup {
                let stop = Selection { received_at: show.received_at + Duration::from_millis(2),
                    map_options: None, stop_ui: true };
                assert!(stop.apply_to_display(0, request));
                let again = Selection { received_at: show.received_at + Duration::from_millis(3), ..show };
                assert!(again.apply_to_display(0, request));
            }
        });
        if let Some(mut peer) = old_socket {
            let teardown = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
            assert!(teardown.first_line.starts_with("TEARDOWN "));
            assert!(!DROPPED.load(Ordering::Acquire), "stop must not wait for the blocked capture");
            reply(&mut f.car, &teardown, 200, &[]).await;
            assert_eq!(timeout(Duration::from_secs(1), peer.read(&mut [0])).await.unwrap().unwrap(), 0);
        }
        assert!(timeout(Duration::from_millis(100), f.car.read_u8()).await.is_err());
        assert_eq!(OPENS.load(Ordering::SeqCst), 1);
        RELEASE.store(true, Ordering::Release);
        let setup = timeout(Duration::from_secs(3), read(&mut f.car)).await.unwrap();
        assert!(setup.first_line.starts_with("SETUP "));
        assert_eq!(OPENS.load(Ordering::SeqCst), 2);
        assert!(DROPPED.load(Ordering::Acquire));
        reply(&mut f.car, &setup, 503, &[]).await;
        assert!(timeout(Duration::from_millis(250), f.car.read_u8()).await.is_err());
        drop(selection);
        timeout(Duration::from_secs(2), worker).await.unwrap().unwrap();
    }

    #[test]
    fn idle_probe_resets_the_granted_window_only_for_main_recovery() {
        let panel = declared(vec![display(110, MAIN), display(111, BMW_IC_UUID)]).unwrap();
        let origin = ProbeOrigin { main: 48, display_index: 0, selection: 0, show_revision: 0 };
        let mut request = Request::default();
        let show = Selection { received_at: Instant::now(), map_options: Some(0), stop_ui: false };
        assert!(show.apply_to_display(0, &mut request));
        let ready = show.received_at + BMW_FIRST_IDR_WINDOW;
        let fresh = Some(ready + BMW_FIRST_IDR_WINDOW);
        assert_eq!(origin.idle_deadline(&request, &panel, 47, None, ready), fresh);
        assert_eq!(origin.idle_deadline(&request, &panel, 48, Some(request.show_revision), ready), fresh);
        assert_eq!(origin.idle_deadline(&request, &panel, 48, None, ready), request.first_idr_deadline(&panel));
        request.first_idr_written.store(true, Ordering::Release);
        assert_eq!(origin.idle_deadline(&request, &panel, 47, None, ready), None);
        let retired = ProbeRetirement {
            stream: RetiredStream { connection: 36, late_setup: None, unconfirmed_setup: false, recover_after_timeout: false, sender_until_teardown: None },
            wrote_idr: false, served_show: None,
        };
        assert!(Cleanup::from_probe(origin, 0, 1, retired).probe_origin.is_none());
    }

    #[test]
    fn finishing_a_slow_probe_refresh_cannot_extend_a_reselected_grant() {
        let panel = declared(vec![display(110, MAIN), display(111, BMW_IC_UUID)]).unwrap();
        let origin = ProbeOrigin { main: 47, display_index: 0, selection: 0, show_revision: 0 };
        let mut request = Request::default();
        let show = Selection { received_at: Instant::now(), map_options: Some(0), stop_ui: false };
        let ready = show.received_at + BMW_FIRST_IDR_WINDOW;
        assert!(show.apply_to_display(0, &mut request));
        assert_eq!(origin.first_idr_after_probe_work(&request, &panel, ready), Some(ready + BMW_FIRST_IDR_WINDOW));
        let stop = Selection { received_at: ready, map_options: None, stop_ui: true };
        assert!(stop.apply_to_display(0, &mut request));
        assert_eq!(origin.first_idr_after_probe_work(&request, &panel, ready), None);
        let again = Selection { received_at: ready + Duration::from_millis(1), ..show };
        assert!(again.apply_to_display(0, &mut request));
        assert_eq!(origin.first_idr_after_probe_work(&request, &panel, again.received_at), None);
    }

    #[tokio::test]
    async fn instrument_probe_retries_when_no_sample_was_available_before_setup() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, time::timeout};
        static FIRST_OPEN: AtomicBool = AtomicBool::new(true);
        let (mut f, _, _main, _peer) = fixture_with_live_main_display(true, BMW_IC_UUID, Offer::BmwInstrument).await;
        Arc::get_mut(&mut f.session).unwrap().software_receiver = false;
        f.session.params.pipeline.lock().control_ready = true;
        let displays = f.session.control.cluster_display.get().unwrap().clone();
        let (selection, rx) = watch::channel(Request::default());
        let worker = tokio::spawn(run(displays, f.session.clone(), rx,
            |_, _, _| (!FIRST_OPEN.swap(false, Ordering::AcqRel)).then_some(FixtureMap), ready_map, None, true));
        let hint = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
        assert_eq!(bplist::parse(&hint.body).unwrap().get("type").and_then(Value::as_str), Some("suggestUI"));
        reply(&mut f.car, &hint, 200, &[]).await;
        let setup = timeout(Duration::from_secs(3), read(&mut f.car)).await.unwrap();
        assert!(setup.first_line.starts_with("SETUP "));
        reply(&mut f.car, &setup, 503, &[]).await;
        assert!(timeout(Duration::from_millis(1_200), f.car.read_u8()).await.is_err(),
            "a SETUP written to the receiver spends the probe even if it is rejected");
        drop(selection);
        timeout(Duration::from_secs(2), worker).await.unwrap().unwrap();
    }

    #[derive(Clone, Copy, PartialEq, Eq)]
    enum ProbeExit {
        IdleBorrowShow, IdleBorrowStop,
        TimeoutShow, IdleShow, IdleQueuedHint, IdleStop, IdleReselected, IdleDisconnect, IdleQueuedDisconnect, IdleVideoEof,
        Stop, CardChanged, Reselected, Disconnect, DeclaredCanvas, Refresh, EarlyShowRefresh,
        EarlyShowRebindBeforeReply, EarlyShowRebindDuringConnect,
        PromptShow, PromptStop, PromptDisconnect, BoundaryShow, BoundaryShowOptions, BoundaryFollowupOptions, BoundaryAfterWrite, ShowDuringProbeSetup,
        LateReplyAfterEarlyShow, StopDuringLateProbeSetup, FailedSocketAfterLateProbeSetup,
    }

    async fn exercise_instrument_probe(exit: ProbeExit) {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, net::TcpListener, time::timeout};
        const BMW_SAFE: [i32; 4] = [514, 192, 612, 526];
        // 1920脳900 AVC SPS/PPS with a synthetic IDR NAL for transport assertions.
        const BMW_SAMPLE: &[u8] = &[
            0,0,0,1,103,66,192,40,217,0,120,7,63,159,1,16,0,0,3,0,16,0,0,3,0,64,241,131,36,128,
            0,0,0,1,104,203,131,203,32,0,0,0,1,101,128,
        ];
        static IDLE_SAMPLES: AtomicUsize = AtomicUsize::new(0);
        static IDLE_OPENS: AtomicUsize = AtomicUsize::new(0);
        #[derive(Default)]
        struct ProbeMap { declared: bool, bound_card: Option<AtomicU64>, boundary: bool, tagged: bool }
        impl MapSource for ProbeMap {
            fn projected_route() -> Option<Option<u64>> { Some(Some(7)) }
            fn sample(&self, request: Sample) -> Option<Vec<u8>> {
                if self.tagged {
                    let tag = IDLE_SAMPLES.fetch_add(1, Ordering::AcqRel) as u8 + 1;
                    if matches!(request, Sample::Next(false, _)) { return Some(vec![0,0,0,1,0x41,tag]); }
                    return Some([SAMPLE, &[tag]].concat());
                }
                if self.boundary {
                    return Some(match request {
                        // An expired preflight can be resampled before the first
                        // write. Keep TCP backpressure on that replacement IDR too.
                        Sample::First(_) | Sample::Next(true, _) => {
                            let mut frame = SAMPLE.to_vec();
                            frame.resize(512 * 1024, 0x55);
                            frame
                        }
                        Sample::Next(false, _) => vec![0, 0, 0, 1, 0x41, 0x80],
                        Sample::Clear(_) => panic!("unexpected clear during probe handoff"),
                    });
                }
                if let Some(card) = &self.bound_card {
                    let tag = [card.load(Ordering::Acquire) as u8, SCENE.load(Ordering::Acquire) as u8 + 1];
                    if matches!(request, Sample::Next(_, _)) && DELAY_DRAW.swap(false, Ordering::AcqRel) {
                        assert!(matches!(request, Sample::Next(true, _)), "delay an old IDR across the handoff");
                        DRAW_STARTED.store(true, Ordering::Release);
                        let deadline = Instant::now() + Duration::from_secs(2);
                        while DRAW_STARTED.load(Ordering::Acquire) && Instant::now() < deadline {
                            std::thread::sleep(Duration::from_millis(1));
                        }
                    }
                    let bytes = if matches!(request, Sample::Next(false, _)) {
                        &[0, 0, 0, 1, 0x41, 0x80][..]
                    } else { BMW_SAMPLE };
                    return Some([bytes, &tag].concat());
                }
                if self.declared {
                    return Some([DECLARED_SAMPLE, &[u8::from(DECLARED_NARROW_VIEW.load(Ordering::Acquire))]].concat());
                }
                Some(SAMPLE.to_vec())
            }

            fn is_current(&self) -> bool {
                self.bound_card.as_ref().is_none_or(|card| card.load(Ordering::Acquire) == LIVE_CARD.load(Ordering::Acquire))
            }

            fn supports_card_rebind(&self) -> bool { self.bound_card.is_some() }

            fn rebind_card(&self, card: u64) -> bool {
                let Some(bound) = &self.bound_card else { return false; };
                if card == 0 || card != LIVE_CARD.load(Ordering::Acquire) { return false; }
                bound.store(card, Ordering::Release);
                true
            }

            fn set_presentation(&self, presentation: Presentation) -> bool {
                if self.declared {
                    let narrow = presentation.background == [4, 2, 88, 64];
                    if narrow { assert_eq!(presentation.safe, [8, 6, 64, 48]); }
                    else {
                        assert_eq!(presentation.safe, [4, 2, 88, 64]);
                        assert_eq!(presentation.background, [0, 0, 96, 72]);
                    }
                    DECLARED_NARROW_VIEW.store(narrow, Ordering::Release);
                }
                if self.bound_card.is_some() {
                    assert_eq!(presentation.safe, BMW_SAFE);
                    assert_eq!(presentation.background, [0, 0, 1920, 900]);
                }
                true
            }
        }
        static OPENED: AtomicBool = AtomicBool::new(false);
        static DECLARED_OPENED: AtomicBool = AtomicBool::new(false);
        static DECLARED_NARROW_VIEW: AtomicBool = AtomicBool::new(false);
        static REFRESH_OPENED: AtomicBool = AtomicBool::new(false);
        let declared = exit == ProbeExit::DeclaredCanvas;
        let change_before_reply = exit == ProbeExit::EarlyShowRebindBeforeReply;
        let change_during_connect = exit == ProbeExit::EarlyShowRebindDuringConnect;
        let failed_late_socket = exit == ProbeExit::FailedSocketAfterLateProbeSetup;
        let late_probe_setup = matches!(exit, ProbeExit::LateReplyAfterEarlyShow | ProbeExit::StopDuringLateProbeSetup) ||
            failed_late_socket;
        let show_during_probe_setup = exit == ProbeExit::ShowDuringProbeSetup || late_probe_setup;
        let early_formal_show = exit == ProbeExit::EarlyShowRefresh || change_before_reply || change_during_connect;
        let early_show = early_formal_show || show_during_probe_setup;
        let refresh = early_formal_show || exit == ProbeExit::Refresh;
        let prompt_show = exit == ProbeExit::PromptShow;
        let prompt_stop = exit == ProbeExit::PromptStop;
        let new_overlays = exit == ProbeExit::BoundaryShowOptions;
        let show_after_write = exit == ProbeExit::BoundaryAfterWrite;
        let followup = exit == ProbeExit::BoundaryFollowupOptions;
        let boundary = exit == ProbeExit::BoundaryShow || new_overlays || show_after_write || followup;
        let idle_show = matches!(exit, ProbeExit::TimeoutShow | ProbeExit::IdleShow | ProbeExit::IdleQueuedHint | ProbeExit::IdleBorrowShow);
        let continued = idle_show || matches!(exit, ProbeExit::Stop | ProbeExit::Disconnect | ProbeExit::DeclaredCanvas | ProbeExit::Refresh);
        let replace_map = exit == ProbeExit::CardChanged;
        let (mut f, _, _main, _peer) = fixture_with_live_main_display(true, BMW_IC_UUID, Offer::BmwInstrument).await;
        let borrow_modes = matches!(exit, ProbeExit::IdleBorrowShow | ProbeExit::IdleBorrowStop).then(|| {
            let modes = Arc::new(parking_lot::Mutex::new(crate::modes::Modes::initial()));
            f.session.params.pipeline.lock().main_video_connection.as_mut().unwrap().resource_grant = Some((modes.clone(), 0));
            modes
        });
        static MAP_TCP_OPENING: AtomicBool = AtomicBool::new(false);
        static MAP_TCP_RESUME: AtomicBool = AtomicBool::new(false);
        if change_during_connect {
            struct MapConnect;
            impl crate::airplay::SocketProvider for MapConnect {
                fn open_tcp(&self, host: &str, port: u16, _: u32) -> Option<tokio::net::TcpStream> {
                    MAP_TCP_OPENING.store(true, Ordering::Release);
                    let deadline = Instant::now() + Duration::from_secs(2);
                    while !MAP_TCP_RESUME.load(Ordering::Acquire) && Instant::now() < deadline {
                        std::thread::sleep(Duration::from_millis(1));
                    }
                    let socket = std::net::TcpStream::connect((host, port)).ok()?;
                    socket.set_nonblocking(true).ok()?;
                    tokio::net::TcpStream::from_std(socket).ok()
                }
                fn open_udp(&self, _: &str, _: u16) -> Option<tokio::net::UdpSocket> { None }
            }
            Arc::get_mut(&mut f.session).unwrap().factory = Arc::new(MapConnect);
        }
        if boundary {
            struct LimitedSocket;
            impl crate::airplay::SocketProvider for LimitedSocket {
                fn open_tcp(&self, host: &str, port: u16, _: u32) -> Option<tokio::net::TcpStream> {
                    let socket = std::net::TcpStream::connect((host, port)).ok()?;
                    socket2::SockRef::from(&socket).set_send_buffer_size(4096).ok()?;
                    socket.set_nonblocking(true).ok()?;
                    tokio::net::TcpStream::from_std(socket).ok()
                }
                fn open_udp(&self, _: &str, _: u16) -> Option<tokio::net::UdpSocket> { None }
            }
            Arc::get_mut(&mut f.session).unwrap().factory = Arc::new(LimitedSocket);
        }
        let session = Arc::get_mut(&mut f.session).unwrap();
        session.software_receiver = false;
        if early_show { session.params.head_unit_profile = "bmw_id85".into(); }
        f.session.params.pipeline.lock().control_ready = true;
        let mut displays = f.session.control.cluster_display.get().unwrap().clone();
        let ingress = Ingress::default();
        if refresh {
            let info = Value::dict(vec![("displays", Value::array(vec![display(110, MAIN), Value::dict(vec![
                ("type", Value::int(111)), ("uuid", Value::str(BMW_IC_UUID)),
                ("widthPixels", Value::int(1920)), ("heightPixels", Value::int(900)),
                ("viewAreas", Value::array(vec![Value::dict(vec![
                    ("widthPixels", Value::int(1920)), ("heightPixels", Value::int(900)),
                    ("safeArea", Value::dict(vec![
                        ("originXPixels", Value::int(BMW_SAFE[0].into())), ("originYPixels", Value::int(BMW_SAFE[1].into())),
                        ("widthPixels", Value::int(BMW_SAFE[2].into())), ("heightPixels", Value::int(BMW_SAFE[3].into())),
                    ])),
                ])])),
            ])]))]);
            displays = Offer::BmwInstrument.resolve(&info, &accepted_alt_screen()).unwrap();
        }
        if declared {
            let area = Value::dict(vec![
                ("widthPixels", Value::int(96)), ("heightPixels", Value::int(72)),
                ("safeArea", Value::dict(vec![
                    ("originXPixels", Value::int(4)), ("originYPixels", Value::int(2)),
                    ("widthPixels", Value::int(88)), ("heightPixels", Value::int(64)),
                ])),
            ]);
            let info = Value::dict(vec![("displays", Value::array(vec![display(110, MAIN), Value::dict(vec![
                ("type", Value::int(111)), ("uuid", Value::str(BMW_IC_UUID)),
                ("widthPixels", Value::int(96)), ("heightPixels", Value::int(72)),
                ("initialViewArea", Value::int(0)), ("viewAreas", Value::array(vec![
                    Value::dict(vec![("widthPixels", Value::int(96)), ("heightPixels", Value::int(72))]),
                    area,
                    Value::dict(vec![
                        ("originXPixels", Value::int(4)), ("originYPixels", Value::int(2)),
                        ("widthPixels", Value::int(88)), ("heightPixels", Value::int(64)),
                        ("safeArea", Value::dict(vec![
                            ("originXPixels", Value::int(8)), ("originYPixels", Value::int(6)),
                            ("widthPixels", Value::int(64)), ("heightPixels", Value::int(48)),
                        ])),
                    ]),
                ])),
            ])]))]);
            displays = Offer::BmwInstrument.resolve(&info, &accepted_alt_screen()).unwrap();
            assert_eq!((displays[0].width, displays[0].height, displays[0].encoder_fps), (96, 72, 5));
            ingress.configure_views(&displays);
            let update = Value::dict(vec![("uuid", Value::str(BMW_IC_UUID)), ("viewAreaIndex", Value::int(1))]);
            assert_eq!(ingress.update_area(&update, Instant::now()), Some(true));
        }
        let rx = ingress.attach(BMW_IC_UUID.into(), Instant::now(), Request::default());
        let selection = match &*ingress.state.lock() {
            IngressState::Active { request, .. } => request.clone(),
            _ => unreachable!(),
        };
        static REPLACED: AtomicBool = AtomicBool::new(false);
        fn replaced_map() -> MapStatus {
            let status = ready_map();
            if REPLACED.load(Ordering::Acquire) {
                MapStatus { round: status.round + 1, card: status.card + 1, ..status }
            } else { status }
        }
        static LIVE_CARD: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(1);
        static SCENE: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
        static DELAY_DRAW: AtomicBool = AtomicBool::new(false);
        static DRAW_STARTED: AtomicBool = AtomicBool::new(false);
        fn changing_map() -> MapStatus {
            let card = LIVE_CARD.load(Ordering::Acquire);
            let scene = SCENE.load(Ordering::Acquire);
            MapStatus { card, ready: card != 0, guidance: scene, scene, ..ready_map() }
        }
        let map_status = if replace_map { replaced_map } else if refresh {
            LIVE_CARD.store(1, Ordering::Release);
            SCENE.store(0, Ordering::Release);
            changing_map
        } else { ready_map };
        let open = if idle_show {
            IDLE_SAMPLES.store(0, Ordering::Release);
            IDLE_OPENS.store(0, Ordering::Release);
            |_: &Display, _, _| {
                IDLE_OPENS.fetch_add(1, Ordering::AcqRel);
                Some(ProbeMap { tagged: true, ..Default::default() })
            }
        } else if exit == ProbeExit::Stop || show_during_probe_setup && !failed_late_socket {
            OPENED.store(false, Ordering::Release);
            |_: &Display, _, _| {
                assert!(!OPENED.swap(true, Ordering::AcqRel), "showUI must retain the probe encoder");
                Some(ProbeMap::default())
            }
        } else if declared {
            |d: &Display, _, _| {
                assert!(!DECLARED_OPENED.swap(true, Ordering::AcqRel), "showUI must retain the declared-canvas encoder");
                assert_eq!((d.width, d.height, d.encoder_fps), (96, 72, 5));
                assert_eq!(d.safe, [4, 2, 88, 64], "the probe must open with the current receiver view");
                Some(ProbeMap { declared: true, ..Default::default() })
            }
        } else if refresh {
            REFRESH_OPENED.store(false, Ordering::Release);
            |display: &Display, _, card| {
                assert!(!REFRESH_OPENED.swap(true, Ordering::AcqRel), "source refresh must keep the original encoder");
                assert_eq!((display.width, display.height), (1920, 900));
                assert_eq!(display.safe, BMW_SAFE);
                Some(ProbeMap { bound_card: Some(AtomicU64::new(card)), ..Default::default() })
            }
        } else if boundary {
            |_: &Display, _, _| Some(ProbeMap { boundary: true, ..Default::default() })
        } else { |_: &Display, _, _| Some(ProbeMap::default()) };
        if early_formal_show {
            selection.send_modify(|request| {
                request.display_index = Some(0);
                assert!(Selection { received_at: Instant::now(), map_options: Some(0), stop_ui: false }.apply(request));
            });
        }
        let worker = tokio::spawn(run(displays, f.session.clone(), rx, open, map_status, None, true));
        if !early_formal_show {
            let hint = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
            assert_eq!(bplist::parse(&hint.body).unwrap().get("type").and_then(Value::as_str), Some("suggestUI"));
            reply(&mut f.car, &hint, 200, &[]).await;
        }

        let setup = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
        assert!(setup.first_line.starts_with("SETUP "));
        let body = bplist::parse(&setup.body).unwrap();
        let stream = setup_stream::select(&body, 111, false).unwrap();
        assert_eq!(stream.get("uuid").and_then(Value::as_str), Some(BMW_IC_UUID));
        let connection = stream.get("streamConnectionID").and_then(Value::as_int).unwrap();
        let video = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let allocated = instrument_allocation(BMW_IC_UUID, connection, &video);
        if prompt_show {
            assert!(timeout(Duration::from_millis(120), video.accept()).await.is_err(),
                "an unanswered SETUP must not open the video socket");
        }
        if show_during_probe_setup {
            ingress.queue("showUI", &command(BMW_IC_UUID, MAP_URL), Instant::now(), || true);
            assert!(selection.borrow().has_live_grant());
            let delay = if late_probe_setup { BMW_FIRST_IDR_WINDOW + Duration::from_millis(100) }
                else { Duration::from_millis(120) };
            assert!(timeout(delay, f.car.read_u8()).await.is_err(),
                "the matching showUI must keep the original SETUP pending");
            if exit == ProbeExit::StopDuringLateProbeSetup {
                ingress.queue("stopUI", &command(BMW_IC_UUID, MAP_URL), Instant::now(), || true);
                assert!(!selection.borrow().has_live_grant());
                let teardown = timeout(Duration::from_secs(1), read(&mut f.car)).await.unwrap();
                assert!(teardown.first_line.starts_with("TEARDOWN "));
                let body = bplist::parse(&teardown.body).unwrap();
                let stream = setup_stream::select(&body, 111, false).unwrap();
                assert_eq!(stream.get("streamConnectionID").and_then(Value::as_int), Some(connection));
                reply(&mut f.car, &setup, 200, &allocated).await;
                let retired = bplist::encode(&Value::dict(vec![
                    ("streamConnectionID", Value::int(connection)), ("status", Value::int(0)),
                ]));
                reply(&mut f.car, &teardown, 200, &retired).await;
                assert!(timeout(Duration::from_millis(120), video.accept()).await.is_err(),
                    "stopped selection must never dial a late allocation");
                assert!(timeout(Duration::from_millis(120), f.car.read_u8()).await.is_err(),
                    "stopped selection must not receive a new SETUP");
                drop(ingress);
                drop(selection);
                timeout(Duration::from_secs(2), worker).await.unwrap().unwrap();
                return;
            }
        }
        if change_before_reply { LIVE_CARD.store(0, Ordering::Release); }
        if failed_late_socket {
            drop(video);
            reply(&mut f.car, &setup, 200, &allocated).await;
            let teardown = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
            assert!(teardown.first_line.starts_with("TEARDOWN "));
            reply(&mut f.car, &teardown, 200, &[]).await;
            let retry = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
            assert!(retry.first_line.starts_with("SETUP "));
            let body = bplist::parse(&retry.body).unwrap();
            let stream = setup_stream::select(&body, 111, false).unwrap();
            assert_ne!(stream.get("streamConnectionID").and_then(Value::as_int), Some(connection));
            reply(&mut f.car, &retry, 503, &[]).await;
            assert!(timeout(Duration::from_millis(120), f.car.read_u8()).await.is_err(),
                "a failed recovery SETUP must not repeat automatically");
            drop(ingress);
            drop(selection);
            timeout(Duration::from_secs(2), worker).await.unwrap().unwrap();
            return;
        }
        reply(&mut f.car, &setup, 200, &allocated).await;
        if change_during_connect {
            timeout(Duration::from_secs(1), async {
                while !MAP_TCP_OPENING.load(Ordering::Acquire) { tokio::time::sleep(Duration::from_millis(1)).await; }
            }).await.unwrap();
            LIVE_CARD.store(0, Ordering::Release);
            MAP_TCP_RESUME.store(true, Ordering::Release);
        }
        let (mut socket, _) = timeout(Duration::from_secs(2), video.accept()).await.unwrap().unwrap();
        let rebind_before_first_frame = change_before_reply || change_during_connect;
        if rebind_before_first_frame {
            tokio::select! {
                _ = tokio::time::sleep(Duration::from_millis(140)) => {},
                _ = f.car.read_u8() => panic!("the same map round must keep the confirmed SETUP"),
                _ = socket.read_u8() => panic!("the retired card must not send the first IDR"),
            }
            SCENE.store(1, Ordering::Release);
            LIVE_CARD.store(2, Ordering::Release);
        }
        assert!(early_show || timeout(Duration::from_millis(120), socket.read_u8()).await.is_err(),
            "SETUP 200 must leave time for showUI before any unsolicited video");
        if exit == ProbeExit::PromptDisconnect {
            f.session.control.close();
            assert_eq!(timeout(Duration::from_millis(300), socket.read(&mut [0])).await.unwrap().unwrap(), 0);
            timeout(Duration::from_millis(300), worker).await.unwrap().unwrap();
            return;
        }
        if prompt_show || prompt_stop {
            selection.send_modify(|request| {
                request.display_index = Some(0);
                assert!(Selection { received_at: Instant::now(), map_options: prompt_show.then_some(0), stop_ui: prompt_stop }.apply(request));
            });
        }
        let select_at_boundary = |received_at| {
            selection.send_modify(|request| {
                request.display_index = Some(0);
                let options = if new_overlays { map_url_options(BMW_MAP_URL).unwrap() } else { 0 };
                assert!(Selection { received_at, map_options: Some(options), stop_ui: false }.apply(request));
            });
        };
        let key = airplay::stream_key(f.session.shared.as_ref().unwrap(), connection as u64);
        for opcode in [1, 0].into_iter().filter(|_| !prompt_stop) {
            let mut header = [0; 128];
            timeout(Duration::from_secs(2), socket.read_exact(&mut header)).await.unwrap().unwrap();
            assert_eq!(header[4], opcode);
            let mut body = vec![0; u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];
            if boundary && opcode == 0 {
                assert!(body.len() > 256 * 1024, "hold the probe IDR in flight with TCP backpressure");
                if !show_after_write { select_at_boundary(Instant::now()); }
            }
            timeout(Duration::from_secs(2), socket.read_exact(&mut body)).await.unwrap().unwrap();
            if show_after_write && opcode == 0 {
                // Model the control reader timestamp relative to the actual write,
                // independently of test-runner scheduling and TCP receive latency.
                let written = timeout(Duration::from_secs(2), async {
                    loop {
                        if let Some(&at) = selection.borrow().probe_written_at.get() { break at; }
                        tokio::task::yield_now().await;
                    }
                }).await.unwrap();
                select_at_boundary(written + PROBE_HANDOFF_GRACE);
            }
            if (declared || refresh) && opcode == 1 {
                let w = f32::from_le_bytes(header[16..20].try_into().unwrap());
                let h = f32::from_le_bytes(header[20..24].try_into().unwrap());
                let size = if refresh { (1920, 900) } else { (96, 72) };
                assert_eq!((w, h), (size.0 as f32, size.1 as f32));
                assert_eq!(crate::h264::avcc_dimensions(&body), Some(size));
            }
            if early_formal_show && opcode == 0 {
                let plain = crate::crypto::chacha_open(&key, &crate::crypto::nonce64(0), &body, &header).unwrap();
                assert_eq!(plain[4] & 31, 5);
                let expected = if rebind_before_first_frame { [2, 2] } else { [1, 1] };
                assert_eq!(&plain[plain.len() - 2..], &expected);
            }
        }
        assert_eq!(selection.borrow().has_live_grant(), early_show || prompt_show || boundary);
        if show_during_probe_setup {
            assert!(selection.borrow().first_idr_written.load(Ordering::Acquire));
            assert!(timeout(Duration::from_millis(100), f.car.read_u8()).await.is_err());
        } else if !early_show && !boundary {
            // A live 5 fps IC can legitimately deliver its next frame after 200 ms.
            // Before showUI, the probe must still be the only frame.
            let quiet_ms = if prompt_show { 100 } else { 250 };
            assert!(timeout(Duration::from_millis(quiet_ms), socket.read_u8()).await.is_err());
        }
        if followup {
            timeout(Duration::from_secs(2), async {
                while !selection.borrow().first_idr_written.load(Ordering::Acquire) {
                    tokio::task::yield_now().await;
                }
            }).await.unwrap();
            selection.send_modify(|request| {
                let options = map_url_options(BMW_MAP_URL);
                let show = Selection { received_at: Instant::now(), map_options: options, stop_ui: false };
                assert!(show.apply(request));
                let repeat = Selection { received_at: show.received_at + Duration::from_micros(1), ..show };
                assert!(!repeat.apply(request));
            });
        }
        if boundary {
            let mut header = [0; 128];
            timeout(Duration::from_secs(2), socket.read_exact(&mut header)).await.unwrap().unwrap();
            assert!(selection.borrow().first_idr_written.load(Ordering::Acquire));
            assert_eq!(header[4], 0);
            let mut body = vec![0; u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];
            timeout(Duration::from_secs(2), socket.read_exact(&mut body)).await.unwrap().unwrap();
            let key = airplay::stream_key(f.session.shared.as_ref().unwrap(), connection as u64);
            let plain = crate::crypto::chacha_open(&key, &crate::crypto::nonce64(1), &body, &header).unwrap();
            assert_eq!(plain[4] & 31, 1, "the next frame must be a delta on the existing decoder, not a duplicate IDR");
        }
        let probe_samples = IDLE_SAMPLES.load(Ordering::Acquire);
        if borrow_modes.is_some() || matches!(exit, ProbeExit::IdleShow | ProbeExit::IdleQueuedHint | ProbeExit::IdleStop |
            ProbeExit::IdleReselected | ProbeExit::IdleDisconnect | ProbeExit::IdleQueuedDisconnect | ProbeExit::IdleVideoEof) {
            tokio::select! {
                _ = tokio::time::sleep(Duration::from_millis(2300)) => (),
                _ = socket.read_u8() => panic!("waiting probe wrote video or closed TCP"),
                _ = f.car.read_u8() => panic!("waiting probe retired the BMW allocation"),
            }
            if let Some(modes) = &borrow_modes {
                assert!(modes.lock().change(&Value::dict(vec![("resources", Value::array(vec![Value::dict(vec![
                    ("resourceID", Value::int(1)), ("transferType", Value::int(3)),
                    ("transferPriority", Value::int(500)), ("unborrowConstraint", Value::int(1000)),
                ])]))])));
                f.session.owned.store(false, Ordering::Release);
                f.session.params.pipeline.lock().main_video_connection = None;
                selection.send_modify(|_| {});
                tokio::select! {
                    _ = tokio::time::sleep(Duration::from_millis(150)) => (),
                    _ = socket.read_u8() => panic!("borrow must hold the idle socket"),
                    _ = f.car.read_u8() => panic!("borrow must not release type111"),
                }
            }
            if exit == ProbeExit::IdleDisconnect {
                tokio::time::pause();
                for _ in 0..90 {
                    tokio::time::advance(Duration::from_secs(1)).await;
                    tokio::task::yield_now().await;
                }
                tokio::time::resume();
                assert!(timeout(Duration::from_millis(100), f.car.read_u8()).await.is_err());
                assert!(timeout(Duration::from_millis(100), socket.read_u8()).await.is_err());
            }
            if idle_show {
                assert_eq!(IDLE_SAMPLES.load(Ordering::Acquire), probe_samples, "sampling must pause");
            }
        }
        let control = f.session.control.clone();
        let writer = if matches!(exit, ProbeExit::IdleQueuedHint | ProbeExit::IdleQueuedDisconnect) {
            // An already configured IC can receive showUI on the event channel
            // while a new navigation suggestion is queued behind a control write.
            let guard = control.hold_writer_for_test().await;
            let before = control.last_cseq_for_test();
            let modes = Arc::new(parking_lot::Mutex::new(crate::modes::Modes::initial()));
            control.bind_modes(modes.clone());
            control.set_unclaimed_hud_route(Some(7), modes.lock().navigation_receiver_epoch());
            selection.send_modify(|_| {});
            timeout(Duration::from_secs(2), async {
                while control.last_cseq_for_test() == before { tokio::task::yield_now().await; }
            }).await.expect("the navigation hint must be waiting for the writer");
            Some(guard)
        } else { None };
        if matches!(exit, ProbeExit::IdleDisconnect | ProbeExit::IdleQueuedDisconnect) {
            control.close();
            assert_eq!(timeout(Duration::from_secs(1), socket.read(&mut [0])).await.unwrap().unwrap(), 0);
            timeout(Duration::from_secs(1), worker).await.unwrap().unwrap();
            return;
        }
        if exit == ProbeExit::IdleVideoEof {
            tokio::io::AsyncWriteExt::shutdown(&mut socket).await.unwrap();
        } else if matches!(exit, ProbeExit::IdleStop | ProbeExit::IdleBorrowStop | ProbeExit::IdleReselected) {
            let stop = Instant::now();
            ingress.queue("stopUI", &command(BMW_IC_UUID, ""), stop, || true);
            if exit == ProbeExit::IdleReselected {
                ingress.queue("showUI", &command(BMW_IC_UUID, MAP_URL), stop + Duration::from_micros(1), || true);
            }
        } else if idle_show {
            if exit == ProbeExit::TimeoutShow {
                let sent = *selection.borrow().probe_written_at.get().unwrap();
                tokio::time::sleep_until((sent + Duration::from_secs(2)).into()).await;
            }
            let show = Instant::now();
            for at in [show, show + Duration::from_micros(1)] {
                ingress.queue("showUI", &command(BMW_IC_UUID, MAP_URL), at, || true);
            }
            if let Some(modes) = borrow_modes {
                tokio::select! {
                    _ = tokio::time::sleep(Duration::from_millis(150)) => (),
                    _ = socket.read_u8() => panic!("showUI must wait for the main sender"),
                    _ = f.car.read_u8() => panic!("showUI must not rebuild type111"),
                }
                assert_eq!(IDLE_SAMPLES.load(Ordering::Acquire), probe_samples);
                assert!(modes.lock().change(&Value::dict(vec![("resources", Value::array(vec![Value::dict(vec![
                    ("resourceID", Value::int(1)), ("transferType", Value::int(4)),
                ])]))])));
                f.session.params.pipeline.lock().main_video_connection = Some(crate::pipeline::MainVideoConnection {
                    id: 48, resource_grant: Some((modes, 2)),
                });
                f.session.owned.store(true, Ordering::Release);
            }
        } else if !early_show && !prompt_show && !prompt_stop && !boundary {
            if replace_map { REPLACED.store(true, Ordering::Release); }
            selection.send_modify(|request| {
                request.display_index = Some(0);
                let now = Instant::now();
                if exit == ProbeExit::Reselected {
                    assert!(Selection { received_at: now, map_options: None, stop_ui: true }.apply(request));
                }
                assert!(Selection { received_at: now + Duration::from_micros(1), map_options: Some(0), stop_ui: false }.apply(request));
            });
        }
        if continued {
            if idle_show {
                let (header, config) = timeout(Duration::from_secs(2), read_instrument_packet(&mut socket)).await.unwrap();
                assert_eq!(header[4], 1, "ID8.5 must refresh config on the original idle socket");
                assert_eq!(crate::h264::avcc_dimensions(&config), Some((64, 48)));
            }
            let mut header = [0; 128];
            timeout(Duration::from_secs(1), socket.read_exact(&mut header)).await
                .expect("the probe socket must carry the first frame after showUI").unwrap();
            assert_eq!(header[4], 0, "no duplicate VideoConfig before the live IDR");
            let mut body = vec![0; u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];
            timeout(Duration::from_secs(1), socket.read_exact(&mut body)).await.unwrap().unwrap();
            let plain = crate::crypto::chacha_open(&key, &crate::crypto::nonce64(1), &body, &header)
                .expect("the continued frame must use the original stream ID and the next cipher nonce");
            let sample = if declared { DECLARED_SAMPLE } else if refresh { BMW_SAMPLE } else { SAMPLE };
            let nal = crate::screen::annexb_nals(sample).pop().unwrap();
            if idle_show {
                assert_eq!(IDLE_OPENS.load(Ordering::Acquire), 1);
                assert_eq!(&plain[4..], [nal, &[probe_samples as u8 + 1]].concat(), "resume with a newly sampled IDR");
                drop(writer);
                let (header, body) = read_instrument_packet(&mut socket).await;
                assert_eq!(header[4], 0);
                let next = crate::crypto::chacha_open(&key, &crate::crypto::nonce64(2), &body, &header).unwrap();
                assert_eq!(next[4] & 31, 1, "the repeated showUI must not trigger another IDR");
            } else if refresh {
                assert_eq!(&plain[4..], [nal, &[1, 1]].concat());
            } else if declared {
                assert_eq!(&plain[4..], [nal, &[0]].concat());
            } else {
                assert_eq!(&plain[4..], nal);
            }
            assert!(selection.borrow().first_idr_written.load(Ordering::Acquire));
            assert!(timeout(Duration::from_millis(100), f.car.read_u8()).await.is_err());
        }
        if declared {
            let update = Value::dict(vec![("uuid", Value::str(BMW_IC_UUID)), ("viewAreaIndex", Value::int(2))]);
            assert_eq!(ingress.update_area(&update, Instant::now()), Some(true));
            let mut header = [0; 128];
            timeout(Duration::from_secs(2), socket.read_exact(&mut header)).await.unwrap().unwrap();
            assert_eq!(header[4], 0);
            let mut body = vec![0; u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];
            timeout(Duration::from_secs(1), socket.read_exact(&mut body)).await.unwrap().unwrap();
            let plain = crate::crypto::chacha_open(&key, &crate::crypto::nonce64(2), &body, &header)
                .expect("the new viewport must use the same stream and encoder");
            let nal = crate::screen::annexb_nals(DECLARED_SAMPLE).pop().unwrap();
            assert_eq!(&plain[4..], [nal, &[1]].concat());
            assert!(timeout(Duration::from_millis(80), f.car.read_u8()).await.is_err());
        }
        if continued || early_show {
            if refresh && !rebind_before_first_frame {
                let mut nonce = if early_show { 1 } else { 2 };
                DELAY_DRAW.store(true, Ordering::Release);
                selection.send_modify(|request| request.keyframe = request.keyframe.wrapping_add(1));
                timeout(Duration::from_secs(2), async {
                    while !DRAW_STARTED.load(Ordering::Acquire) { tokio::time::sleep(Duration::from_millis(1)).await; }
                }).await.expect("the old card must have a sample in flight");
                LIVE_CARD.store(2, Ordering::Release);
                DRAW_STARTED.store(false, Ordering::Release);
                for (card, scene) in [(2, 0), (2, 1), (2, 2), (3, 2)] {
                    if LIVE_CARD.load(Ordering::Acquire) != card {
                        LIVE_CARD.store(0, Ordering::Release);
                        tokio::select! {
                            _ = tokio::time::sleep(Duration::from_millis(230)) => {},
                            _ = f.car.read_u8() => panic!("the source handoff must keep the original instrument allocation"),
                            _ = socket.read_u8() => panic!("the old source must not write while the new source is pending"),
                        }
                        LIVE_CARD.store(card, Ordering::Release);
                    }
                    SCENE.store(scene, Ordering::Release);
                    let mut header = [0; 128];
                    timeout(Duration::from_secs(2), socket.read_exact(&mut header)).await
                        .expect("card and scene changes must deliver a fresh frame on the original socket").unwrap();
                    assert_eq!(header[4], 0);
                    let mut body = vec![0; u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];
                    timeout(Duration::from_secs(2), socket.read_exact(&mut body)).await.unwrap().unwrap();
                    let plain = crate::crypto::chacha_open(&key, &crate::crypto::nonce64(nonce), &body, &header)
                        .expect("the original cipher must keep its counter across each refresh");
                    assert_eq!(plain[4] & 31, 5);
                    assert_eq!(&plain[plain.len() - 2..], &[card as u8, scene as u8 + 1],
                        "the IDR must contain the new source and scene, not a delayed sample");
                    nonce += 1;
                    assert!(timeout(Duration::from_millis(60), f.car.read_u8()).await.is_err());
                }
            }
            if exit == ProbeExit::Disconnect {
                f.session.control.close();
                assert_eq!(timeout(Duration::from_millis(300), socket.read(&mut [0])).await
                    .expect("an ended session must release the continued socket promptly").unwrap(), 0);
                timeout(Duration::from_millis(300), worker).await.unwrap().unwrap();
                return;
            }
            selection.send_modify(|request| {
                assert!(Selection { received_at: Instant::now(), map_options: None, stop_ui: true }.apply(request));
            });
        }
        if prompt_show || boundary {
            selection.send_modify(|request| {
                assert!(Selection { received_at: Instant::now(), map_options: None, stop_ui: true }.apply(request));
            });
        }
        let teardown = timeout(Duration::from_secs(3), read(&mut f.car)).await.unwrap();
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        let body = bplist::parse(&teardown.body).unwrap();
        let retired = setup_stream::select(&body, 111, false).unwrap();
        assert_eq!(retired.get("uuid").and_then(Value::as_str), Some(BMW_IC_UUID));
        // Confirmed allocations are retired by UUID. The original video socket
        // must remain reserved until that selective TEARDOWN is acknowledged.
        assert!(timeout(Duration::from_millis(100), socket.read_u8()).await.is_err());
        reply(&mut f.car, &teardown, 200, &[]).await;
        assert_eq!(timeout(Duration::from_secs(2), socket.read(&mut [0])).await.unwrap().unwrap(), 0);
        if matches!(exit, ProbeExit::CardChanged | ProbeExit::Reselected | ProbeExit::IdleReselected) {
            let setup = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
            assert!(setup.first_line.starts_with("SETUP "));
            let body = bplist::parse(&setup.body).unwrap();
            let stream = setup_stream::select(&body, 111, false).unwrap();
            let new_id = stream.get("streamConnectionID").and_then(Value::as_int).unwrap();
            assert_ne!(new_id, connection);
            if exit == ProbeExit::IdleReselected {
                reply(&mut f.car, &setup, 200, &instrument_allocation(BMW_IC_UUID, new_id, &video)).await;
                let (mut new_socket, _) = timeout(Duration::from_secs(2), video.accept()).await.unwrap().unwrap();
                assert_eq!(read_instrument_packet(&mut new_socket).await.0[4], 1);
                let grant_at = selection.borrow().grant_since.unwrap();
                reply(&mut f.car, &teardown, 200, &[]).await;
                ingress.queue("stopUI", &command(BMW_IC_UUID, ""), grant_at - Duration::from_micros(1), || true);
                let key = airplay::stream_key(f.session.shared.as_ref().unwrap(), new_id as u64);
                for nonce in 0..2 {
                    let (header, body) = read_instrument_packet(&mut new_socket).await;
                    assert_eq!(header[4], 0);
                    let plain = crate::crypto::chacha_open(&key, &crate::crypto::nonce64(nonce), &body, &header).unwrap();
                    if nonce == 0 { assert_eq!(plain[4] & 31, 5); }
                }
                assert!(selection.borrow().has_live_grant());
                assert!(timeout(Duration::from_millis(150), f.car.read_u8()).await.is_err());
                control.close();
                timeout(Duration::from_secs(1), worker).await.unwrap().unwrap();
                return;
            }
            reply(&mut f.car, &setup, 503, &[]).await;
        }
        assert!(timeout(Duration::from_millis(150), f.car.read_u8()).await.is_err());
        drop(ingress);
        drop(selection);
        timeout(Duration::from_secs(2), worker).await.unwrap().unwrap();
    }

    #[tokio::test]
    async fn bmw_repeats_an_early_hint_once_after_navigation_confirmation() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, time::timeout};

        struct RouteMap;
        impl MapSource for RouteMap {
            fn sample(&self, _: Sample) -> Option<Vec<u8>> { Some(SAMPLE.to_vec()) }
            fn projected_route() -> Option<Option<u64>> { Some(Some(7)) }
        }

        for (confirmed_before_hint, stopped_before_confirmation) in [(false, false), (true, false), (false, true)] {
            let (mut f, info, _main, _peer) = fixture_with_live_main_display(true, BMW_IC_UUID, Offer::BmwInstrument).await;
            let modes = Arc::new(parking_lot::Mutex::new(crate::modes::Modes::initial()));
            let control = &f.session.control;
            control.bind_modes(modes.clone());
            control.set_unclaimed_hud_route(Some(7), modes.lock().navigation_receiver_epoch());
            let confirm = || {
                let mut state = modes.lock();
                let (claim, lease) = state.navigation_begin().unwrap();
                assert!(state.commit_aux(&claim));
                *control.navigation_confirmation.lock() = Some((7, lease));
            };
            if confirmed_before_hint { confirm(); }
            let mut workers = Vec::new();
            let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
                |_| true, |_, _, _| Some(RouteMap), ready_map);
            let hint = timeout(Duration::from_secs(3), read(&mut f.car)).await.unwrap();
            let body = bplist::parse(&hint.body).unwrap();
            assert_eq!(body.get("type").and_then(Value::as_str), Some("suggestUI"));
            reply(&mut f.car, &hint, 200, &[]).await;

            if stopped_before_confirmation {
                assert!(commands.handle("stopUI", &command(BMW_IC_UUID, "")));
            }
            if !confirmed_before_hint { confirm(); }
            if !confirmed_before_hint && !stopped_before_confirmation {
                let retried = timeout(Duration::from_secs(3), read(&mut f.car)).await
                    .expect("an early hint must be repeated once the same route is confirmed");
                assert_eq!(retried.body, hint.body);
                reply(&mut f.car, &retried, 200, &[]).await;
            }
            assert!(timeout(Duration::from_millis(1200), f.car.read_u8()).await.is_err());
            drop(commands);
            workers.pop().unwrap().await.unwrap();
        }
    }

    #[tokio::test]
    async fn bmw_repeats_the_mixed_route_hint_once_after_foreground_context() {
        use crate::screen_resource::tests::{read, reply};
        use std::sync::atomic::AtomicI64;
        use tokio::{io::AsyncReadExt, time::timeout};

        static ENTRY: AtomicI64 = AtomicI64::new(0);
        struct MixedRouteMap;
        impl MapSource for MixedRouteMap {
            fn sample(&self, _: Sample) -> Option<Vec<u8>> { Some(SAMPLE.to_vec()) }
            fn projected_route() -> Option<Option<u64>> { Some(Some(7)) }
        }

        let (mut f, info, _main, _peer) = fixture_with_live_main_display(true, BMW_IC_UUID, Offer::BmwInstrument).await;
        let modes = Arc::new(parking_lot::Mutex::new(crate::modes::Modes::initial()));
        f.session.control.bind_modes(modes.clone());
        f.session.control.set_unclaimed_hud_route(Some(7), modes.lock().navigation_receiver_epoch());
        let mut workers = Vec::new();
        let commands = Commands::with_source_since(&info, &accepted_alt_screen(), f.session.clone(), Instant::now(),
            &mut workers, |_| true, |_, _, _| Some(MixedRouteMap), ready_map, Some(|| ENTRY.load(Ordering::Acquire)));
        let hint = timeout(Duration::from_secs(3), read(&mut f.car)).await.unwrap();
        assert_eq!(bplist::parse(&hint.body).unwrap().get("type").and_then(Value::as_str), Some("suggestUI"));
        reply(&mut f.car, &hint, 200, &[]).await;

        ENTRY.store(1, Ordering::Release);
        let context = timeout(Duration::from_secs(3), read(&mut f.car)).await.unwrap();
        assert_eq!(bplist::parse(&context.body).unwrap().get("type").and_then(Value::as_str), Some("changeUIContext"));
        let rejection = bplist::encode(&Value::dict(vec![("status", Value::int(-1))]));
        reply(&mut f.car, &context, 200, &rejection).await;
        assert!(timeout(Duration::from_millis(400), f.car.read_u8()).await.is_err());

        ENTRY.store(2, Ordering::Release);
        let context = read(&mut f.car).await;
        ENTRY.store(0, Ordering::Release);
        reply(&mut f.car, &context, 200, &[]).await;
        assert!(timeout(Duration::from_millis(400), f.car.read_u8()).await.is_err());

        // The original hint preceded a main-screen loss. Use the newly opened connection.
        f.session.params.pipeline.lock().main_video_connection.as_mut().unwrap().id += 1;
        ENTRY.store(3, Ordering::Release);
        let context = read(&mut f.car).await;
        assert_eq!(bplist::parse(&context.body).unwrap().get("type").and_then(Value::as_str), Some("changeUIContext"));
        assert!(timeout(Duration::from_millis(400), f.car.read_u8()).await.is_err());
        reply(&mut f.car, &context, 200, &[]).await;
        let retried = timeout(Duration::from_secs(3), read(&mut f.car)).await
            .expect("the accepted map context must allow a second suggestion for the existing mixed route");
        assert_eq!(retried.body, hint.body);
        reply(&mut f.car, &retried, 200, &[]).await;

        ENTRY.store(4, Ordering::Release);
        let context = timeout(Duration::from_secs(3), read(&mut f.car)).await.unwrap();
        assert_eq!(bplist::parse(&context.body).unwrap().get("type").and_then(Value::as_str), Some("changeUIContext"));
        reply(&mut f.car, &context, 200, &[]).await;
        assert!(timeout(Duration::from_millis(1200), f.car.read_u8()).await.is_err());
        assert!(!f.session.control.confirmed_navigation(7));
        drop(commands);
        for worker in workers { worker.await.unwrap(); }
    }

    #[tokio::test]
    async fn bmw_retries_the_same_page_after_main_reconnect_or_delayed_route_eligibility() {
        use crate::screen_resource::tests::{read, reply};
        use std::sync::atomic::AtomicI64;
        use tokio::{io::AsyncReadExt, time::timeout};

        static ENTRY: AtomicI64 = AtomicI64::new(0);
        struct MixedRouteMap;
        impl MapSource for MixedRouteMap {
            fn sample(&self, _: Sample) -> Option<Vec<u8>> { Some(SAMPLE.to_vec()) }
            fn projected_route() -> Option<Option<u64>> { Some(Some(7)) }
        }

        for wait_for_route in [false, true] {
            ENTRY.store(0, Ordering::Release);
            let (mut f, info, _main, _peer) = fixture_with_live_main_display(true, BMW_IC_UUID, Offer::BmwInstrument).await;
            let modes = Arc::new(parking_lot::Mutex::new(crate::modes::Modes::initial()));
            f.session.control.bind_modes(modes.clone());
            let epoch = modes.lock().navigation_receiver_epoch();
            f.session.control.set_unclaimed_hud_route(Some(7), epoch);
            let mut workers = Vec::new();
            let commands = Commands::with_source_since(&info, &accepted_alt_screen(), f.session.clone(), Instant::now(),
                &mut workers, |_| true, |_, _, _| Some(MixedRouteMap), ready_map, Some(|| ENTRY.load(Ordering::Acquire)));
            let hint = read(&mut f.car).await;
            assert_eq!(bplist::parse(&hint.body).unwrap().get("type").and_then(Value::as_str), Some("suggestUI"));
            reply(&mut f.car, &hint, 200, &[]).await;

            if wait_for_route {
                f.session.control.set_unclaimed_hud_route(None, epoch);
            }
            ENTRY.store(1, Ordering::Release);
            let context = read(&mut f.car).await;
            assert_eq!(bplist::parse(&context.body).unwrap().get("type").and_then(Value::as_str), Some("changeUIContext"));
            if !wait_for_route {
                f.session.params.pipeline.lock().main_video_connection.as_mut().unwrap().id += 1;
            }
            reply(&mut f.car, &context, 200, &[]).await;

            if wait_for_route {
                assert!(timeout(Duration::from_millis(400), f.car.read_u8()).await.is_err());
                f.session.control.set_unclaimed_hud_route(Some(7), epoch);
            } else {
                let reopened_context = read(&mut f.car).await;
                assert_eq!(reopened_context.body, context.body);
                assert!(timeout(Duration::from_millis(400), f.car.read_u8()).await.is_err());
                reply(&mut f.car, &reopened_context, 200, &[]).await;
            }
            let retry = read(&mut f.car).await;
            assert_eq!(retry.body, hint.body);
            reply(&mut f.car, &retry, 200, &[]).await;
            drop(commands);
            for worker in workers { worker.await.unwrap(); }
        }
    }

    #[tokio::test]
    async fn bmw_counts_the_first_hint_written_after_a_context_ack() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, time::timeout};

        static PROBING: AtomicBool = AtomicBool::new(false);
        static RESUME: AtomicBool = AtomicBool::new(false);
        struct PausedImage;
        impl MapSource for PausedImage {
            fn sample(&self, _: Sample) -> Option<Vec<u8>> { Some(SAMPLE.to_vec()) }
            fn projected_route() -> Option<Option<u64>> { Some(Some(7)) }
            fn has_image(_: &Display, _: u64) -> bool {
                PROBING.store(true, Ordering::Release);
                let deadline = Instant::now() + Duration::from_secs(3);
                while !RESUME.load(Ordering::Acquire) && Instant::now() < deadline {
                    std::thread::sleep(Duration::from_millis(2));
                }
                RESUME.load(Ordering::Acquire)
            }
        }

        let (mut f, _, _main, _peer) = fixture_with_live_main_display(true, BMW_IC_UUID, Offer::BmwInstrument).await;
        let modes = Arc::new(parking_lot::Mutex::new(crate::modes::Modes::initial()));
        f.session.control.bind_modes(modes.clone());
        f.session.control.set_unclaimed_hud_route(Some(7), modes.lock().navigation_receiver_epoch());
        let display = f.session.control.cluster_display.get().unwrap()[0].clone();
        let (commands, rx) = test_commands(Instant::now());
        let (ack, received) = watch::channel(None);
        let worker = tokio::spawn(run(vec![display], f.session.clone(), rx, |_, _, _| Some(PausedImage), ready_map,
            Some(ForegroundMapContext { foreground: || 1, received }), false));
        timeout(Duration::from_secs(2), async {
            while !PROBING.load(Ordering::Acquire) { tokio::task::yield_now().await; }
        }).await.unwrap();
        ack.send_replace(Some(ForegroundMapAck { entry: 1, connection: 47, route: Some(7) }));
        RESUME.store(true, Ordering::Release);
        let hint = read(&mut f.car).await;
        assert_eq!(bplist::parse(&hint.body).unwrap().get("type").and_then(Value::as_str), Some("suggestUI"));
        reply(&mut f.car, &hint, 200, &[]).await;
        assert!(timeout(Duration::from_millis(1400), f.car.read_u8()).await.is_err(),
            "the suggestion first written after the acknowledgement already covers this context");
        drop(commands);
        worker.await.unwrap();
    }

    #[tokio::test]
    async fn bmw_retains_the_context_ack_while_the_route_is_unavailable() {
        use crate::screen_resource::tests::{read, reply};
        use std::sync::atomic::{AtomicI64, AtomicU64};
        use tokio::time::timeout;

        static ENTRY: AtomicI64 = AtomicI64::new(0);
        static ROUTE: AtomicU64 = AtomicU64::new(7);
        struct RestoredRoute;
        impl MapSource for RestoredRoute {
            fn sample(&self, _: Sample) -> Option<Vec<u8>> { Some(SAMPLE.to_vec()) }
            fn projected_route() -> Option<Option<u64>> {
                let route = ROUTE.load(Ordering::Acquire);
                Some((route != 0).then_some(route))
            }
        }

        let (mut f, info, _main, _peer) = fixture_with_live_main_display(true, BMW_IC_UUID, Offer::BmwInstrument).await;
        let modes = Arc::new(parking_lot::Mutex::new(crate::modes::Modes::initial()));
        f.session.control.bind_modes(modes.clone());
        f.session.control.set_unclaimed_hud_route(Some(7), modes.lock().navigation_receiver_epoch());
        let mut workers = Vec::new();
        let commands = Commands::with_source_since(&info, &accepted_alt_screen(), f.session.clone(), Instant::now(),
            &mut workers, |_| true, |_, _, _| Some(RestoredRoute), ready_map, Some(|| ENTRY.load(Ordering::Acquire)));
        let hint = read(&mut f.car).await;
        assert_eq!(bplist::parse(&hint.body).unwrap().get("type").and_then(Value::as_str), Some("suggestUI"));
        reply(&mut f.car, &hint, 200, &[]).await;
        ROUTE.store(0, Ordering::Release);
        ENTRY.store(1, Ordering::Release);
        let context = read(&mut f.car).await;
        assert_eq!(bplist::parse(&context.body).unwrap().get("type").and_then(Value::as_str), Some("changeUIContext"));
        ROUTE.store(7, Ordering::Release);
        reply(&mut f.car, &context, 200, &[]).await;
        let retried = timeout(Duration::from_secs(3), read(&mut f.car)).await
            .expect("the existing route must retry after its source becomes available again");
        assert_eq!(retried.body, hint.body);
        reply(&mut f.car, &retried, 200, &[]).await;
        drop(commands);
        for worker in workers { worker.await.unwrap(); }
    }
    #[tokio::test]
    async fn instrument_phase_uses_the_mixed_route_with_no_audio_claim() {
        let f = crate::screen_resource::tests::Fixture::new(crate::modes::Modes::initial()).await;
        let control = &f.session.control;
        let modes = Arc::new(parking_lot::Mutex::new(crate::modes::Modes::initial()));
        control.bind_modes(modes.clone());
        control.set_unclaimed_hud_route(Some(7), modes.lock().navigation_receiver_epoch());
        assert!(!control.confirmed_navigation(7));
        assert!(matches!(instrument_phase(control, Some(7)), Some(NavigationPhase::Guiding { route: 7, confirmed: false, .. })));
        assert!(instrument_phase(control, Some(8)).is_none());
    }

    #[tokio::test]
    async fn instrument_phase_returns_to_cruising_after_native_take_and_release() {
        let f = crate::screen_resource::tests::Fixture::new(crate::modes::Modes::initial()).await;
        let control = &f.session.control;
        let modes = Arc::new(parking_lot::Mutex::new(crate::modes::Modes::initial()));
        control.bind_modes(modes.clone());
        let lease = {
            let mut state = modes.lock();
            let (claim, lease) = state.navigation_begin().unwrap();
            assert!(state.commit_aux(&claim));
            lease
        };
        *control.navigation_confirmation.lock() = Some((7, lease));
        assert!(matches!(instrument_phase(control, Some(7)), Some(NavigationPhase::Guiding { route: 7, confirmed: true, .. })));
        for active in [true, false] {
            assert!(modes.lock().change(&Value::dict(vec![("appStates", Value::array(vec![Value::dict(vec![
                ("appStateID", Value::int(3)), ("state", Value::Bool(active)),
            ])]))])));
            assert_eq!(matches!(instrument_phase(control, None), Some(NavigationPhase::Cruising)), !active);
        }
    }

    #[tokio::test]
    async fn instrument_hint_withdraws_a_route_replaced_during_the_final_map_check() {
        use tokio::{io::AsyncReadExt, time::timeout};
        static CHECKS: AtomicUsize = AtomicUsize::new(0);
        static ROUTE: AtomicUsize = AtomicUsize::new(7);
        struct RouteMap;
        impl MapSource for RouteMap {
            fn sample(&self, _: Sample) -> Option<Vec<u8>> { Some(SAMPLE.to_vec()) }
            fn projected_route() -> Option<Option<u64>> { Some(Some(ROUTE.load(Ordering::Acquire) as u64)) }
        }
        let (mut f, info, _main, _peer) = fixture_with_live_main_display(true, BMW_IC_UUID, Offer::BmwInstrument).await;
        let modes = Arc::new(parking_lot::Mutex::new(crate::modes::Modes::initial()));
        f.session.control.bind_modes(modes.clone());
        f.session.control.set_unclaimed_hud_route(Some(7), modes.lock().navigation_receiver_epoch());
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(RouteMap), || {
                if CHECKS.fetch_add(1, Ordering::AcqRel) == 1 { ROUTE.store(8, Ordering::Release); }
                ready_map()
            });
        timeout(Duration::from_secs(2), async {
            while ROUTE.load(Ordering::Acquire) != 8 { tokio::task::yield_now().await; }
        }).await.unwrap();
        assert!(timeout(Duration::from_millis(150), f.car.read_u8()).await.is_err());
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[tokio::test]
    async fn bmw_can_refresh_an_unanswered_hint_when_guidance_starts_and_ends() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, time::timeout};
        static PHASE: AtomicUsize = AtomicUsize::new(0);
        struct RouteMap;
        impl MapSource for RouteMap {
            fn sample(&self, _: Sample) -> Option<Vec<u8>> { Some(SAMPLE.to_vec()) }
            fn projected_route() -> Option<Option<u64>> {
                match PHASE.load(Ordering::Acquire) {
                    0 => Some(None),
                    1 => None,
                    route => Some(Some(route as u64)),
                }
            }
        }
        let (mut f, info, _main, _peer) = fixture_with_live_main_display(true, BMW_IC_UUID, Offer::BmwInstrument).await;
        let modes = Arc::new(parking_lot::Mutex::new(crate::modes::Modes::initial()));
        f.session.control.bind_modes(modes.clone());
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(RouteMap), ready_map);
        for phase in [0, 2, 0] {
            let route = (phase > 1).then_some(phase as u64);
            f.session.control.set_unclaimed_hud_route(route, modes.lock().navigation_receiver_epoch());
            PHASE.store(phase, Ordering::Release);
            let hint = timeout(Duration::from_secs(3), read(&mut f.car)).await.unwrap();
            let body = bplist::parse(&hint.body).unwrap();
            assert_eq!(body.get("type").and_then(Value::as_str), Some("suggestUI"));
            assert_eq!(body.get("params").and_then(|p| p.get("urls")),
                Some(&Value::array(vec![Value::str(MAP_URL)])));
            reply(&mut f.car, &hint, 200, &[]).await;
            PHASE.store(1, Ordering::Release);
            assert!(timeout(Duration::from_millis(1100), f.car.read_u8()).await.is_err());
        }
        assert!(commands.handle("stopUI", &command(BMW_IC_UUID, "")));
        PHASE.store(3, Ordering::Release);
        assert!(timeout(Duration::from_millis(1200), f.car.read_u8()).await.is_err());
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[test]
    fn display_options_reject_invalid_known_flags_and_non_map_content() {
        for query in ["showETA=maybe", "showCompass=no&showCompass=yes", "showETA=0&showETA=yes",
                      "mapsPresentation=instructionCard", "mapsPresentation=map&mapsPresentation=instructioncard",
                      "mapsPresentation=unknown", "mapsPresentation=instructioncard&vendor=a", "showCompass",
                      "showSpeedLimit=yes&showSpeedLimit=no", "showETA=yes&"] {
            let url = format!("{MAP_URL}?{query}");
            assert_eq!(map_url_options(&url), None, "{url}");
            assert_eq!(Selection::parse("showUI", &command(AUX, &url), Instant::now()).unwrap().1.map_options, None);
        }
    }

    #[test]
    fn instrument_urls_share_display_options_without_granting_card_content() {
        for base in [INSTRUMENT_ROOT, MAP_URL] {
            for (query, flags) in [
                ("showETA=no&maneuverLayout=topAligned&showSpeedLimit=no", 12),
                ("showCompass=1&showETA=YES&showSpeedLimit=0&vendor=next", 11),
                ("showCompass=0&showETA=0&showSpeedLimit=1", 4),
                ("showCompass=user&showETA=user&showSpeedLimit=user", 3),
                ("mapsPresentation=anyContent&maneuverLayout=leftAligned", 0),
                ("mapsPresentation=map&custom=1&custom=2", 0),
            ] {
                let url = format!("{base}?{query}");
                assert_eq!(map_url_options(&url), Some(flags), "{url}");
                let show = Selection::parse("showUI", &command(AUX, &url), Instant::now()).unwrap().1;
                assert_eq!(show.map_options, Some(flags));
            }
        }
        let now = Instant::now();
        let (commands, rx) = test_commands(now);
        let show = |ms, url| commands.handle_test_at("showUI", &command(AUX, url), now + Duration::from_millis(ms));
        assert!(show(1, "maps:/car/instrumentcluster?showETA=yes&maneuverLayout=rightAligned"));
        let grant = rx.borrow().grant.clone().unwrap();
        assert!(show(2, "maps:/car/instrumentcluster/map?showETA=1&vendor=abc"));
        assert!(Arc::ptr_eq(&grant, rx.borrow().grant.as_ref().unwrap()));
        assert_eq!(rx.borrow().options_revision, 0);
        assert!(show(3, "maps:/car/instrumentcluster?mapsPresentation=instructionCard"));
        assert!(!grant.load(Ordering::Acquire));
        assert!(show(4, "maps:/car/instrumentcluster/instructioncard?mapsPresentation=map"));
        assert!(!rx.borrow().has_live_grant());
    }

    #[test]
    fn instrument_urls_ignore_extensions_without_logging_them_or_suggesting_cards() {
        let mut info = startup_info(None);
        let Value::Dict(fields) = &mut info else { unreachable!() };
        let root = "maps:/car/instrumentcluster?maneuverLayout=topAligned&private=secret";
        fields.push((Value::str("altScreenSuggestUIURLs"), Value::array(vec![
            Value::str("maps:/car/instrumentcluster?mapsPresentation=instructioncard"),
            Value::str("maps:/car/instrumentcluster/instructioncard"), Value::str(root),
        ])));
        assert_eq!(Display::declared(&info).unwrap().suggest_urls, [root]);
        assert!(!bmw_suggestion_list(&info).contains("secret"));
    }

    #[test]
    fn probe_grace_includes_the_exact_boundary_only() {
        let written = Instant::now();
        let edge = written + PROBE_HANDOFF_GRACE;
        assert!(probe_handoff(written, Some(written)));
        assert!(probe_handoff(written, Some(edge)));
        assert!(!probe_handoff(written, Some(edge + Duration::from_nanos(1))));
        assert!(!probe_handoff(written, None));
    }

    #[test]
    fn early_root_show_requires_the_negotiated_uuid_and_valid_options() {
        for bmw in [false, true] {
            let ingress = Ingress::default();
            let now = Instant::now();
            let id = if bmw { BMW_IC_UUID } else { AUX };
            ingress.queue("showUI", &command(id, INSTRUMENT_ROOT), now, || true);
            let requests = ingress.attach(id.into(), now, Request::default());
            assert!(requests.borrow().has_live_grant());
            ingress.queue("showUI", &command(id, "maps:/car/instrumentcluster?showETA=maybe"),
                now + Duration::from_millis(1), || true);
            assert!(!requests.borrow().has_live_grant());
        }
    }

    #[tokio::test]
    async fn bmw_early_stop_suppresses_suggestions_and_show_resumes_the_instrument_stream() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, net::TcpListener, time::timeout};
        let (mut f, info, _main, _peer) = fixture_with_live_main_display(false, BMW_IC_UUID, Offer::BmwInstrument).await;
        let since = Instant::now();
        f.session.control.cluster_ingress().queue("stopUI", &command(BMW_IC_UUID, ""), since, || true);
        let mut workers = Vec::new();
        let commands = Commands::with_source_since(&info, &accepted_alt_screen(), f.session.clone(), since, &mut workers,
            |_| true, |_, _, _| Some(FixtureMap), ready_map, None);
        assert!(timeout(Duration::from_millis(150), f.car.read_u8()).await.is_err(), "early stop must suppress the first suggestion");

        let video = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let allocated = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("uuid", Value::str(BMW_IC_UUID)),
            ("dataPort", Value::int(i64::from(video.local_addr().unwrap().port()))),
        ])]))]));
        for _ in 0..2 {
            assert!(commands.handle("showUI", &command(BMW_IC_UUID, MAP_URL)));
            let setup = read(&mut f.car).await;
            assert!(setup.first_line.starts_with("SETUP "));
            reply(&mut f.car, &setup, 200, &allocated).await;
            let (mut socket, _) = timeout(Duration::from_secs(2), video.accept()).await.unwrap().unwrap();
            for opcode in [1, 0] {
                let mut header = [0; 128];
                timeout(Duration::from_secs(2), socket.read_exact(&mut header)).await.unwrap().unwrap();
                assert_eq!(header[4], opcode);
                let mut body = vec![0; u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];
                timeout(Duration::from_secs(2), socket.read_exact(&mut body)).await.unwrap().unwrap();
            }
            assert!(commands.handle("stopUI", &command(BMW_IC_UUID, "")));
            let teardown = read(&mut f.car).await;
            assert!(teardown.first_line.starts_with("TEARDOWN "));
            reply(&mut f.car, &teardown, 200, &[]).await;
            assert_eq!(timeout(Duration::from_secs(2), socket.read(&mut [0])).await.unwrap().unwrap(), 0);
            assert!(timeout(Duration::from_millis(150), f.car.read_u8()).await.is_err());
        }
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[tokio::test]
    async fn bmw_missing_setup_reply_can_retire_the_original_stream() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::io::AsyncReadExt;
        let (mut f, info, _main, _peer) = fixture_with_live_main_display(false, BMW_IC_UUID, Offer::AwaitingDisplays).await;
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(FixtureMap), ready_map);
        assert!(commands.handle("showUI", &command(BMW_IC_UUID, MAP_URL)));
        let setup = tokio::time::timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
        let setup_body = bplist::parse(&setup.body).unwrap();
        let id = setup_stream::select(&setup_body, 111, false).unwrap().get("streamConnectionID").unwrap().clone();
        // The fixture reader itself only waits two seconds.
        tokio::time::sleep(crate::rtsp::RtspChannel::SCREEN_SETUP_TIMEOUT).await;
        let teardown = read(&mut f.car).await;
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        let teardown_body = bplist::parse(&teardown.body).unwrap();
        assert_eq!(setup_stream::select(&teardown_body, 111, false).unwrap().get("streamConnectionID"), Some(&id));
        let not_found = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("uuid", Value::str(BMW_IC_UUID)),
            ("streamConnectionID", id.clone()), ("status", Value::int(-6727)),
        ])]))]));
        reply(&mut f.car, &teardown, 404, &not_found).await;
        let teardown = read(&mut f.car).await;
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        let ack = bplist::encode(&Value::dict(vec![("streamConnectionID", id)]));
        reply(&mut f.car, &teardown, 200, &ack).await;
        let next = tokio::time::timeout(Duration::from_secs(3), read(&mut f.car)).await.unwrap();
        assert!(next.first_line.starts_with("SETUP "));
        // A late success of the old CSeq must not tear down this allocation.
        reply(&mut f.car, &setup, 200, &[]).await;
        let mut byte = [0_u8; 1];
        assert!(tokio::time::timeout(Duration::from_millis(200), f.car.read(&mut byte)).await.is_err());
    }

    #[tokio::test]
    async fn bmw_late_setup_reply_is_retired_with_its_own_id_without_dialing() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{net::TcpListener, time::timeout};
        let (mut f, info, _main, _peer) = fixture_with_live_main_display(false, BMW_IC_UUID, Offer::AwaitingDisplays).await;
        let video = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(FixtureMap), ready_map);
        let show = command(BMW_IC_UUID, MAP_URL);
        let shown_at = Instant::now();
        assert!(commands.handle_test_at("showUI", &show, shown_at));
        let setup = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
        assert!(setup.first_line.starts_with("SETUP "));
        // Let the ordinary RTSP reply timeout elapse with the old allocation unresolved.
        tokio::time::sleep_until((shown_at + Duration::from_millis(8300)).into()).await;
        let setup_body = bplist::parse(&setup.body).unwrap();
        let id = setup_stream::select(&setup_body, 111, false).unwrap().get("streamConnectionID").unwrap().clone();
        let allocated = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("uuid", Value::str(BMW_IC_UUID)), ("streamConnectionID", id.clone()),
            ("dataPort", Value::int(i64::from(video.local_addr().unwrap().port()))),
        ])]))]));
        reply(&mut f.car, &setup, 200, &allocated).await;
        let teardown = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        let teardown_body = bplist::parse(&teardown.body).unwrap();
        let stream = setup_stream::select(&teardown_body, 111, false).unwrap();
        assert_eq!(stream.get("uuid"), Some(&Value::str(BMW_IC_UUID)));
        // A reply that identifies a different allocation cannot release the UUID.
        let wrong = bplist::encode(&Value::dict(vec![("streamConnectionID", Value::int(-1))]));
        reply(&mut f.car, &teardown, 200, &wrong).await;
        let retry = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
        assert_eq!(retry.body, teardown.body);
        let confirmed = bplist::encode(&Value::dict(vec![("streamConnectionID", id.clone())]));
        reply(&mut f.car, &retry, 200, &confirmed).await;
        let recovery = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
        assert!(recovery.first_line.starts_with("SETUP "));
        let recovery_body = bplist::parse(&recovery.body).unwrap();
        let recovered = setup_stream::select(&recovery_body, 111, false).unwrap();
        assert_ne!(recovered.get("streamConnectionID"), Some(&id));
        reply(&mut f.car, &recovery, 400, &[]).await;
        assert!(commands.handle("showUI", &show));
        assert!(commands.handle("forceKeyFrame", &command(BMW_IC_UUID, "")));
        let mut unexpected = [0_u8; 1];
        use tokio::io::AsyncReadExt;
        assert!(timeout(Duration::from_millis(150), f.car.read(&mut unexpected)).await.is_err());
        assert!(timeout(Duration::from_millis(100), video.accept()).await.is_err());
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[tokio::test]
    async fn force_keyframe_remains_pending_after_the_encoder_returns_a_delta() {
        use crate::screen_resource::tests::{read, reply};
        use std::sync::atomic::AtomicUsize;
        use tokio::{io::AsyncReadExt, net::TcpListener, time::timeout};
        static SYNC_ATTEMPTS: AtomicUsize = AtomicUsize::new(0);
        struct DelayedIdr;
        impl MapSource for DelayedIdr {
            fn sample(&self, request: Sample) -> Option<Vec<u8>> {
                if let Sample::Next(true, _) = request {
                    if SYNC_ATTEMPTS.fetch_add(1, Ordering::Relaxed) == 0 {
                        return Some(vec![0, 0, 1, 0x41, 0x80]);
                    }
                }
                Some(SAMPLE.to_vec())
            }
        }
        let (mut f, info, _main, _peer) = fixture_with_live_main(false).await;
        let video = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let allocation = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("dataPort", Value::int(i64::from(video.local_addr().unwrap().port()))),
        ])]))]));
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(DelayedIdr), ready_map);
        assert!(commands.handle("showUI", &command(AUX, MAP_URL)));
        let setup = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
        reply(&mut f.car, &setup, 200, &allocation).await;
        let (mut peer, _) = timeout(Duration::from_secs(2), video.accept()).await.unwrap().unwrap();
        async fn read_record(peer: &mut tokio::net::TcpStream) -> (u8, usize) {
            let mut header = [0u8; 128];
            peer.read_exact(&mut header).await.unwrap();
            let length = u32::from_le_bytes(header[..4].try_into().unwrap()) as usize;
            peer.read_exact(&mut vec![0u8; length]).await.unwrap();
            (header[4], length)
        }
        assert_eq!(timeout(Duration::from_secs(2), read_record(&mut peer)).await.unwrap().0, 1);
        let initial = timeout(Duration::from_secs(2), read_record(&mut peer)).await.unwrap();
        assert_eq!(initial.0, 0);
        assert!(commands.handle("forceKeyFrame", &command(AUX, "")));
        assert_eq!(timeout(Duration::from_secs(2), read_record(&mut peer)).await.unwrap(), initial);
        assert_eq!(SYNC_ATTEMPTS.load(Ordering::Relaxed), 2);
        assert!(commands.handle("stopUI", &command(AUX, "")));
        let teardown = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
        reply(&mut f.car, &teardown, 200, &[]).await;
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[tokio::test]
    async fn diplay_card_rebind_keeps_aux_tcp_open_until_teardown_and_restarts_with_an_idr() {
        use crate::screen_resource::tests::{read, reply};
        use std::sync::atomic::AtomicU64;
        use tokio::{io::AsyncReadExt, net::TcpListener, time::timeout};
        static CARD: AtomicU64 = AtomicU64::new(1);
        struct Card(u64);
        impl MapSource for Card {
            fn sample(&self, _: Sample) -> Option<Vec<u8>> { Some(SAMPLE.to_vec()) }
            fn is_current(&self) -> bool { self.0 == CARD.load(Ordering::Acquire) }
        }
        let (mut f, info, _main, _peer) = fixture_with_live_main_display(false, DIPLAY_ALT_UUID, Offer::AwaitingDisplays).await;
        struct RebindDuringSecondConnect;
        impl crate::airplay::SocketProvider for RebindDuringSecondConnect {
            fn open_tcp(&self, host: &str, port: u16, _: u32) -> Option<tokio::net::TcpStream> {
                let socket = std::net::TcpStream::connect((host, port)).ok()?;
                socket.set_nonblocking(true).ok()?;
                let _ = CARD.compare_exchange(2, 3, Ordering::AcqRel, Ordering::Acquire);
                tokio::net::TcpStream::from_std(socket).ok()
            }
            fn open_udp(&self, _: &str, _: u16) -> Option<tokio::net::UdpSocket> { None }
        }
        Arc::get_mut(&mut f.session).unwrap().factory = Arc::new(RebindDuringSecondConnect);
        let video = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let allocation = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("dataPort", Value::int(video.local_addr().unwrap().port().into())),
        ])]))]));
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, card| Some(Card(card)), || MapStatus { card: CARD.load(Ordering::Acquire), ..ready_map() });
        assert!(commands.handle("showUI", &command(DIPLAY_ALT_UUID, MAP_URL)));
        let mut allocations = Vec::new();
        for round in 1..=3 {
            let setup = timeout(Duration::from_secs(3), read(&mut f.car)).await.unwrap();
            assert!(setup.first_line.starts_with("SETUP "));
            let setup_body = bplist::parse(&setup.body).unwrap();
            let stream = setup_stream::select(&setup_body, 111, false).unwrap();
            assert_eq!(stream.get("uuid").and_then(Value::as_str), Some(DIPLAY_ALT_UUID));
            let connection = stream.get("streamConnectionID").and_then(Value::as_int).unwrap();
            assert!(!allocations.contains(&connection));
            allocations.push(connection);
            reply(&mut f.car, &setup, 200, &allocation).await;
            let (mut peer, _) = timeout(Duration::from_secs(2), video.accept()).await.unwrap().unwrap();
            // The middle allocation loses its card during connect and must send zero bytes.
            let packets: &[u8] = if round == 2 { &[] } else { &[1, 0] };
            for &opcode in packets {
                let mut header = [0; 128];
                timeout(Duration::from_secs(2), peer.read_exact(&mut header)).await.unwrap().unwrap();
                assert_eq!(header[4], opcode);
                let mut body = vec![0; u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];
                peer.read_exact(&mut body).await.unwrap();
                if opcode == 0 {
                    let key = airplay::stream_key(&f.session.shared.unwrap(), connection as u64);
                    let plain = crate::crypto::chacha_open(&key, &[0; 12], &body, &header).unwrap();
                    assert_eq!(&plain[4..], crate::screen::annexb_nals(SAMPLE).pop().unwrap());
                }
            }
            if round == 1 { CARD.store(2, Ordering::Release); }
            if round == 3 { assert!(commands.handle("stopUI", &command(DIPLAY_ALT_UUID, ""))); }
            let mut teardown = timeout(Duration::from_secs(3), read(&mut f.car)).await.unwrap();
            assert!(teardown.first_line.starts_with("TEARDOWN "));
            assert_eq!(teardown.body, stream_body(DIPLAY_ALT_UUID, None));
            let mut byte = [0];
            assert!(timeout(Duration::from_millis(40), peer.read(&mut byte)).await.is_err(),
                "DiPlay closes the entire session if an active screen sees EOF before TEARDOWN");
            if round == 1 {
                reply(&mut f.car, &teardown, 500, &[]).await;
                let retry = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
                assert_eq!(retry.body, teardown.body);
                assert!(timeout(Duration::from_millis(40), peer.read(&mut byte)).await.is_err());
                teardown = retry;
            }
            reply(&mut f.car, &teardown, 200, &[]).await;
            assert_eq!(timeout(Duration::from_secs(2), peer.read(&mut byte)).await.unwrap().unwrap(), 0);
        }
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[tokio::test]
    async fn same_round_card_rebind_discards_the_old_frame_and_reuses_show_ui() {
        use crate::screen_resource::tests::{read, reply};
        use std::sync::atomic::AtomicU64;
        use tokio::{io::AsyncReadExt, net::TcpListener, time::timeout};
        static CARD: AtomicU64 = AtomicU64::new(1);
        static OPTIONS: AtomicU64 = AtomicU64::new(0);
        struct RebindingMap(u64);
        impl MapSource for RebindingMap {
            fn sample(&self, request: Sample) -> Option<Vec<u8>> {
                if let Sample::First(options) | Sample::Next(_, options) = request {
                    OPTIONS.store(u64::from(options), Ordering::Release);
                }
                Some(SAMPLE.to_vec())
            }
            fn is_current(&self) -> bool { CARD.load(Ordering::Acquire) == self.0 }
            fn with_frame_write(&self, _: u64, _: u64, _: bool, _: fn() -> MapStatus,
                write: &mut dyn FnMut() -> io::Result<usize>) -> Option<io::Result<usize>> {
                // Rebind at the first write of the already sampled old access unit.
                if self.0 == 1 { CARD.store(2, Ordering::Release); }
                self.is_current().then(write)
            }
        }
        let (mut f, info, _main, _peer) = fixture_with_live_main(false).await;
        let video = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let allocated = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("uuid", Value::str(AUX)),
            ("dataPort", Value::int(i64::from(video.local_addr().unwrap().port()))),
        ])]))]));
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, card| Some(RebindingMap(card)),
            || MapStatus { card: CARD.load(Ordering::Acquire), ..ready_map() });
        assert!(commands.handle("showUI", &command(AUX, MAP_URL)));
        let setup = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
        assert!(setup.first_line.starts_with("SETUP "));
        reply(&mut f.car, &setup, 200, &allocated).await;
        let (mut old_peer, _) = timeout(Duration::from_secs(2), video.accept()).await.unwrap().unwrap();
        let mut header = [0_u8; 128];
        let teardown = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        assert!(timeout(Duration::from_millis(40), old_peer.read(&mut header)).await.is_err(),
            "a replaced card must neither send the old frame nor close the allocated socket before TEARDOWN");
        assert!(timeout(Duration::from_millis(40), f.car.read(&mut header)).await.is_err());
        reply(&mut f.car, &teardown, 200, &[]).await;
        assert_eq!(timeout(Duration::from_secs(2), old_peer.read(&mut header)).await.unwrap().unwrap(), 0);
        let setup = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
        assert!(setup.first_line.starts_with("SETUP "));
        reply(&mut f.car, &setup, 200, &allocated).await;
        let (mut new_peer, _) = timeout(Duration::from_secs(2), video.accept()).await.unwrap().unwrap();
        for opcode in [1, 0] {
            timeout(Duration::from_millis(400), new_peer.read_exact(&mut header)).await
                .expect("prepared IDR should start without waiting for another encoder frame").unwrap();
            assert_eq!(header[4], opcode);
            let mut body = vec![0; u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];
            timeout(Duration::from_secs(2), new_peer.read_exact(&mut body)).await.unwrap().unwrap();
        }
        assert!(commands.handle("showUI", &command(AUX, BMW_MAP_URL)));
        timeout(Duration::from_secs(2), new_peer.read_exact(&mut header)).await.unwrap().unwrap();
        assert_eq!(header[4], 0, "showUI options interrupted the active instrument stream");
        assert_eq!(OPTIONS.load(Ordering::Acquire), u64::from(map_url_options(BMW_MAP_URL).unwrap()));
        assert!(timeout(Duration::from_millis(40), f.car.read(&mut header)).await.is_err());
        assert!(commands.handle("stopUI", &command(AUX, "")));
        let teardown = timeout(Duration::from_secs(3), read(&mut f.car)).await.unwrap();
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        reply(&mut f.car, &teardown, 200, &[]).await;
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    async fn read_instrument_packet(peer: &mut tokio::net::TcpStream) -> ([u8; 128], Vec<u8>) {
        use tokio::{io::AsyncReadExt, time::timeout};
        let mut header = [0; 128];
        timeout(Duration::from_secs(2), peer.read_exact(&mut header)).await.unwrap().unwrap();
        let mut body = vec![0; u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];
        timeout(Duration::from_secs(2), peer.read_exact(&mut body)).await.unwrap().unwrap();
        (header, body)
    }

    #[test]
    fn carwith_display_rebind_has_one_bounded_window_and_respects_declared_rate() {
        let start = tokio::time::Instant::now();
        let lost = MapStatus { ready: false, card: 0, recovery: MapRecovery::CarWithDisplay, ..ready_map() };
        let mut wait = MapRebindWait::default();
        assert!(!wait.expired(start, lost));
        assert!(!wait.expired(start + Duration::from_secs(12), ready_map()));
        assert!(wait.until_live_frame());
        assert!(!wait.expired(start + Duration::from_millis(19999), lost));
        assert!(wait.expired(start + Duration::from_secs(20), lost));
        for (id, limit, expected) in [(BMW_IC_UUID, 60, 5), (BMW_IC_UUID, 3, 3), (AUX, 60, 2)] {
            let mut panel = display(111, id);
            if let Value::Dict(fields) = &mut panel { fields.push((Value::str("maxFPS"), Value::int(limit))); }
            let info = Value::dict(vec![("displays", Value::array(vec![display(110, MAIN), panel]))]);
            let displays = Offer::AwaitingDisplays.resolve(&info, &accepted_alt_screen()).unwrap();
            assert_eq!(displays[0].encoder_fps, expected);
        }
    }

    #[test]
    fn only_one_fresh_amap_check_can_cross_the_last_verifier_poll() {
        let start = tokio::time::Instant::now();
        let deadline = start + CARWITH_REBIND_WINDOW;
        let ready = ready_map();
        let mut wait = MapRebindWait::default();
        wait.window_missed(start, true);
        wait.window_missed(deadline - VERIFY_LIMIT, true);
        assert_eq!(wait.since, Some(start));
        assert!(!wait.begin_final_check(deadline - Duration::from_millis(1), ready));
        assert!(!wait.must_retire(deadline, ready));
        assert!(!wait.begin_final_check(deadline, MapStatus { permission_revision: 0, ..ready }));
        assert!(!wait.begin_final_check(deadline, MapStatus { card: 0, ready: false, ..ready }));
        assert!(wait.begin_final_check(deadline, ready));
        // Failure of the boundary check must not schedule a second IDR.
        wait.window_missed(deadline, true);
        assert!(wait.must_retire(deadline + Duration::from_millis(1), ready));
        assert!(!wait.begin_final_check(deadline + Duration::from_millis(1), ready));
        assert_eq!(wait.since, Some(start));

        let mut late = MapRebindWait::default();
        late.window_missed(start, true);
        assert!(late.must_retire(deadline + VERIFIER_POLL, ready));
        assert!(!late.begin_final_check(deadline + VERIFIER_POLL, ready));
        let mut other = MapRebindWait::default();
        other.window_missed(start, false);
        assert!(other.must_retire(deadline, ready));
        assert!(!other.begin_final_check(deadline, ready));
        let mut service = MapRebindWait::default();
        service.window_missed(start, true);
        assert!(service.expired(deadline, MapStatus { recovery: MapRecovery::Permission, ..ready }));
        assert!(!service.begin_final_check(deadline, ready));
    }

    #[test]
    fn service_recovery_deadlines_do_not_slide_or_extend_an_ordinary_rebind() {
        let start = tokio::time::Instant::now();
        let deadline = start + MAP_SERVICE_RECOVERY;
        let waiting = MapStatus { recovery: MapRecovery::Permission, permission_revision: 0,
            ready: false, card: 0, ..ready_map() };
        let binding = MapStatus { recovery: MapRecovery::Binding, permission_revision: 1, ..waiting };
        let mut ordinary = MapRebindWait::default();
        assert!(!ordinary.expired(start, ready_map()));
        assert!(ordinary.expired(start + MAP_REBIND_WINDOW, ready_map()));
        let mut denied = MapRebindWait::default();
        assert!(!denied.expired(start, waiting));
        assert!(!denied.expired(deadline - Duration::from_millis(1), waiting));
        assert!(denied.expired(deadline, waiting));
        let mut granted = MapRebindWait::default();
        assert!(!granted.expired(start, waiting));
        assert!(!granted.expired(deadline, binding));
        assert!(!granted.expired(deadline + Duration::from_secs(1), ready_map()));
        assert!(granted.expired(deadline + MAP_REBIND_WINDOW, binding));
        let mut revoked = MapRebindWait::default();
        assert!(!revoked.expired(start, waiting));
        assert!(!revoked.expired(deadline, binding));
        assert!(revoked.expired(deadline + Duration::from_millis(1), waiting));
        let mut changed = MapRebindWait::default();
        assert!(!changed.expired(start, waiting));
        assert!(!changed.expired(deadline, binding));
        assert!(changed.expired(deadline + Duration::from_millis(40),
            MapStatus { permission_revision: 2, ..ready_map() }));
    }

    #[tokio::test]
    async fn service_recovery_stop_and_disconnect_ignore_the_late_window() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, net::TcpListener, time::timeout};
        static CARD: AtomicU64 = AtomicU64::new(1);
        static WAITING: tokio::sync::Notify = tokio::sync::Notify::const_new();
        static REBINDS: AtomicUsize = AtomicUsize::new(0);
        static GRANTED: AtomicBool = AtomicBool::new(false);
        static BINDING: tokio::sync::Notify = tokio::sync::Notify::const_new();
        static DRAWING: tokio::sync::Notify = tokio::sync::Notify::const_new();
        static RELEASE: std::sync::Mutex<Option<std::sync::mpsc::Receiver<()>>> = std::sync::Mutex::new(None);
        #[derive(Clone, Copy, PartialEq, Eq)]
        enum Exit { Stop, Disconnect, Revoke, RevokeAfterBind, Reselect }
        struct PausedMap { initial: u64, bound: AtomicU64 }
        impl MapSource for PausedMap {
            fn sample(&self, _: Sample) -> Option<Vec<u8>> {
                if self.initial == 1 && self.bound.load(Ordering::Acquire) == 2 {
                    let rx = RELEASE.lock().unwrap().take().unwrap();
                    DRAWING.notify_one();
                    rx.recv_timeout(Duration::from_secs(5)).unwrap();
                }
                Some(SAMPLE.to_vec())
            }
            fn supports_card_rebind(&self) -> bool { true }
            fn is_current(&self) -> bool { CARD.load(Ordering::Acquire) == self.bound.load(Ordering::Acquire) }
            fn rebind_card(&self, card: u64) -> bool {
                self.bound.store(card, Ordering::Release);
                REBINDS.fetch_add(1, Ordering::AcqRel);
                true
            }
        }
        for exit in [Exit::Stop, Exit::Disconnect, Exit::Revoke, Exit::RevokeAfterBind, Exit::Reselect] {
            REBINDS.store(0, Ordering::Release);
            GRANTED.store(false, Ordering::Release);
            CARD.store(1, Ordering::Release);
            let (mut f, info, _main, _main_peer) = fixture_with_live_main(false).await;
            let video = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let allocated = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
                ("type", Value::int(111)), ("uuid", Value::str(AUX)),
                ("dataPort", Value::int(video.local_addr().unwrap().port().into())),
            ])]))]));
            let mut workers = Vec::new();
            let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers, |_| true,
                |_, _, card| Some(PausedMap { initial: card, bound: AtomicU64::new(card) }), || {
                    let card = CARD.load(Ordering::Acquire);
                    if card == 0 {
                        if GRANTED.load(Ordering::Acquire) {
                            BINDING.notify_waiters();
                            MapStatus { card, ready: false, recovery: MapRecovery::Binding, ..ready_map() }
                        } else {
                            WAITING.notify_waiters();
                            MapStatus { card, ready: false, recovery: MapRecovery::Permission, permission_revision: 0, ..ready_map() }
                        }
                    } else { MapStatus { card, ..ready_map() } }
                });
            assert!(commands.handle("showUI", &command(AUX, MAP_URL)));
            let setup = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
            reply(&mut f.car, &setup, 200, &allocated).await;
            let (mut peer, _) = timeout(Duration::from_secs(2), video.accept()).await.unwrap().unwrap();
            assert_eq!(read_instrument_packet(&mut peer).await.0[4], 1);
            assert_eq!(read_instrument_packet(&mut peer).await.0[4], 0);
            tokio::time::pause();
            CARD.store(0, Ordering::Release);
            timeout(Duration::from_secs(2), WAITING.notified()).await.unwrap();
            let binding = BINDING.notified();
            GRANTED.store(true, Ordering::Release);
            tokio::time::advance(MAP_SERVICE_RECOVERY).await;
            timeout(Duration::from_millis(200), binding).await.unwrap();
            tokio::time::resume();
            let drawing = matches!(exit, Exit::Reselect | Exit::RevokeAfterBind);
            let (tx, rx) = std::sync::mpsc::channel();
            if drawing {
                *RELEASE.lock().unwrap() = Some(rx);
                CARD.store(2, Ordering::Release);
                timeout(Duration::from_secs(1), DRAWING.notified()).await.unwrap();
            }
            match exit {
                Exit::Disconnect => f.session.control.close(),
                Exit::Stop | Exit::Reselect => {
                    assert!(commands.handle("stopUI", &command(AUX, "")));
                    if exit == Exit::Reselect {
                        assert!(commands.handle("showUI", &command(AUX, MAP_URL)));
                    }
                }
                Exit::Revoke | Exit::RevokeAfterBind => {
                    GRANTED.store(false, Ordering::Release);
                    CARD.store(0, Ordering::Release);
                    if drawing { tx.send(()).unwrap(); }
                }
            }
            if matches!(exit, Exit::Stop | Exit::Disconnect) { CARD.store(2, Ordering::Release); }
            if exit != Exit::Disconnect {
                let teardown = timeout(Duration::from_secs(1), read(&mut f.car)).await.unwrap();
                assert!(teardown.first_line.starts_with("TEARDOWN "));
                reply(&mut f.car, &teardown, 200, &[]).await;
                let mut replacement = None;
                if exit == Exit::Reselect {
                    let next = timeout(Duration::from_secs(1), read(&mut f.car)).await.unwrap();
                    assert!(next.first_line.starts_with("SETUP "));
                    assert_ne!(instrument_connection(&setup), instrument_connection(&next));
                    reply(&mut f.car, &next, 200, &allocated).await;
                    let (mut fresh, _) = timeout(Duration::from_secs(1), video.accept()).await.unwrap().unwrap();
                    assert_eq!(read_instrument_packet(&mut fresh).await.0[4], 1);
                    assert_eq!(read_instrument_packet(&mut fresh).await.0[4], 0);
                    tx.send(()).unwrap();
                    replacement = Some(fresh);
                }
                assert!(timeout(Duration::from_millis(150), f.car.read_u8()).await.is_err());
                if let Some(mut fresh) = replacement {
                    assert_eq!(read_instrument_packet(&mut fresh).await.0[4], 0);
                    f.session.control.close();
                }
            }
            assert_eq!(timeout(Duration::from_secs(1), peer.read(&mut [0])).await.unwrap().unwrap(), 0);
            assert_eq!(REBINDS.load(Ordering::Acquire), usize::from(drawing));
            drop(commands);
            timeout(Duration::from_secs(1), workers.pop().unwrap()).await.unwrap().unwrap();
        }
    }

    #[tokio::test]
    async fn camera_borrow_holds_type111_until_instrument_stop_or_refreshes_on_return() {
        exercise_held_instrument(false).await;
    }

    #[tokio::test]
    async fn bmw_main_change_requires_a_new_grant_on_the_same_session() {
        let (mut f, _, _main, _peer) = fixture_with_live_main(false).await;
        let session = Arc::get_mut(&mut f.session).unwrap();
        for (profile, expected) in [("bmw_id85", true), ("bmw_id9", true), ("audi_mib3", false), ("generic", false)] {
            session.params.head_unit_profile = profile.into();
            assert_eq!(bmw_map_session(session), expected);
        }
        session.params.head_unit_profile = "bmw_id85".into();
        session.params.skip_bluetooth_handoff = true;
        assert!(!bmw_map_session(session));
        session.params.skip_bluetooth_handoff = false;
        session.software_receiver = true;
        assert!(!bmw_map_session(session));
        session.software_receiver = false;
        let modes = Arc::new(parking_lot::Mutex::new(crate::modes::Modes::initial()));
        let pipeline = &session.params.pipeline;
        pipeline.lock().main_video_connection.as_mut().unwrap().resource_grant = Some((modes.clone(), 0));
        let mut lease = InstrumentMainLease::capture(session, 47).unwrap();
        pipeline.lock().main_video_connection = None;
        assert_eq!(lease.after_main_change(session, true), None, "socket loss alone is not a Take");
        let take = Value::dict(vec![("resourceID", Value::int(1)), ("transferType", Value::int(1)),
            ("transferPriority", Value::int(500)), ("takeConstraint", Value::int(500)), ("borrowConstraint", Value::int(100))]);
        assert!(modes.lock().change(&Value::dict(vec![("resources", Value::array(vec![take]))])));
        assert_eq!(lease.after_main_change(session, false), None, "unselected or non-BMW");
        assert_eq!(lease.after_main_change(session, true), Some(None));
        modes.lock().request_ui();
        let install = |owner, generation| {
            pipeline.lock().main_video_connection = Some(crate::pipeline::MainVideoConnection {
                id: 48, resource_grant: Some((owner, generation)),
            });
        };
        install(modes.clone(), 0);
        assert_eq!(lease.after_main_change(session, true), Some(None), "stale grant");
        install(Arc::new(parking_lot::Mutex::new(crate::modes::Modes::initial())), 2);
        assert_eq!(lease.after_main_change(session, true), None, "different session");
        install(modes, 2);
        assert_eq!(lease.after_main_change(session, true), Some(Some(48)));
    }

    #[tokio::test]
    async fn bmw_main_take_holds_selected_ic_until_stop_or_live_idr_on_the_same_socket() {
        exercise_held_instrument(true).await;
    }

    async fn exercise_held_instrument(take: bool) {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, net::TcpListener, time::timeout};
        let uuid = if take { BMW_IC_UUID } else { AUX };
        for stop_while_borrowed in [true, false] {
            let (mut f, mut info, _main, _main_peer) = if take {
                fixture_with_live_main_display(false, uuid, Offer::BmwInstrument).await
            } else { fixture_with_live_main(false).await };
            if take {
                let Value::Dict(fields) = &mut info else { unreachable!() };
                fields.push((Value::str("model"), Value::str("MGU-55")));
                let session = Arc::get_mut(&mut f.session).unwrap();
                session.params.head_unit_profile = "bmw_id85".into();
                session.params.carwith_media_rate = Some(watch::channel(Some(48_000)).1);
            }
            let modes = Arc::new(parking_lot::Mutex::new(crate::modes::Modes::initial()));
            let pipeline = &f.session.params.pipeline;
            pipeline.lock().main_video_connection.as_mut().unwrap().resource_grant = Some((modes.clone(), 0));
            let video = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let allocated = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
                ("type", Value::int(111)), ("uuid", Value::str(uuid)),
                ("dataPort", Value::int(video.local_addr().unwrap().port().into())),
            ])]))]));
            let mut workers = Vec::new();
            let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
                |_| true, |_, _, _| Some(FixtureMap), ready_map);
            let show_at = Instant::now();
            if take && !stop_while_borrowed {
                // Coalesce a return before the writer starts. The Take below
                // spans its one-second repeat and must cancel it permanently.
                assert!(commands.handle_test_at("showUI", &command(uuid, MAP_URL), show_at));
                assert!(commands.handle_test_at("stopUI", &command(uuid, ""), show_at + Duration::from_nanos(1)));
            }
            assert!(commands.handle_test_at("showUI", &command(uuid, MAP_URL), show_at + Duration::from_nanos(2)));
            let setup = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
            assert!(setup.first_line.starts_with("SETUP "));
            reply(&mut f.car, &setup, 200, &allocated).await;
            let (mut peer, _) = timeout(Duration::from_secs(2), video.accept()).await.unwrap().unwrap();
            assert_eq!(read_instrument_packet(&mut peer).await.0[4], 1);
            assert_eq!(read_instrument_packet(&mut peer).await.0[4], 0);
            if take && !stop_while_borrowed {
                // The pre-rolled IDR already spent its frame interval in the
                // 500 ms hold. Consume the immediately following live frame.
                assert_eq!(read_instrument_packet(&mut peer).await.0[4], 0);
            }
            let change = |fields| assert!(modes.lock().change(&Value::dict(vec![
                ("resources", Value::array(vec![Value::dict(fields)]))])));
            if take {
                change(vec![("resourceID", Value::int(1)), ("transferType", Value::int(1)),
                    ("transferPriority", Value::int(500)), ("takeConstraint", Value::int(500)),
                    ("borrowConstraint", Value::int(100))]);
                assert_eq!(modes.lock().phone_screen_lease(), None);
            } else {
                change(vec![("resourceID", Value::int(1)), ("transferType", Value::int(3)),
                    ("transferPriority", Value::int(500)), ("unborrowConstraint", Value::int(1000))]);
            }
            f.session.owned.store(false, Ordering::Release);
            pipeline.lock().main_video_connection = None;
            tokio::select! {
                _ = tokio::time::sleep(Duration::from_millis(1300)) => (),
                _ = f.car.read_u8() => panic!("premature instrument teardown"),
                _ = peer.read_u8() => panic!("instrument closed or sent video during borrow"),
            }
            if !stop_while_borrowed {
                if take {
                    assert!(commands.handle("showUI", &command(uuid, MAP_URL)));
                    modes.lock().request_ui();
                } else {
                    change(vec![("resourceID", Value::int(1)), ("transferType", Value::int(4))]);
                }
                f.session.owned.store(true, Ordering::Release);
                assert!(timeout(Duration::from_millis(150), f.car.read_u8()).await.is_err());
                pipeline.lock().main_video_connection = Some(crate::pipeline::MainVideoConnection {
                    id: 48, resource_grant: Some((modes.clone(), 2)),
                });
                let packet = timeout(Duration::from_secs(2), read_instrument_packet(&mut peer)).await.unwrap();
                assert_eq!(packet.0[4], 0);
            }
            assert!(commands.handle("stopUI", &command(uuid, "")));
            let reselect = take && stop_while_borrowed;
            if reselect {
                // Coalesce stop, main return and a new show before the parked
                // worker runs. No old main callback may resume the retired socket.
                modes.lock().request_ui();
                f.session.owned.store(true, Ordering::Release);
                pipeline.lock().main_video_connection = Some(crate::pipeline::MainVideoConnection {
                    id: 48, resource_grant: Some((modes.clone(), 2)),
                });
                assert!(commands.handle("showUI", &command(uuid, MAP_URL)));
            }
            let teardown = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
            assert!(teardown.first_line.starts_with("TEARDOWN "));
            assert_eq!(teardown.body, stream_body(uuid, None));
            if reselect {
                assert!(timeout(Duration::from_millis(100), f.car.read_u8()).await.is_err());
            }
            reply(&mut f.car, &teardown, 200, &[]).await;
            assert_eq!(timeout(Duration::from_secs(2), peer.read(&mut [0])).await.unwrap().unwrap(), 0);
            if reselect {
                let new_setup = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
                assert!(new_setup.first_line.starts_with("SETUP "));
                assert_ne!(new_setup.body, setup.body);
                reply(&mut f.car, &new_setup, 200, &allocated).await;
                let (mut next, _) = timeout(Duration::from_secs(2), video.accept()).await.unwrap().unwrap();
                assert_eq!(timeout(Duration::from_secs(2), read_instrument_packet(&mut next)).await.unwrap().0[4], 1);
                assert_eq!(timeout(Duration::from_secs(2), read_instrument_packet(&mut next)).await.unwrap().0[4], 0);
                assert!(commands.handle("stopUI", &command(uuid, "")));
                let last = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
                assert!(last.first_line.starts_with("TEARDOWN "));
                reply(&mut f.car, &last, 200, &[]).await;
            }
            drop(commands);
            workers.pop().unwrap().await.unwrap();
        }
    }

    #[tokio::test]
    async fn generic_instrument_reuses_allocation_for_a_rebind_and_refreshes_the_scene_with_an_idr() {
        use crate::screen_resource::tests::{read, reply};
        use std::sync::atomic::AtomicU64;
        use tokio::{io::AsyncReadExt, net::TcpListener, time::timeout};
        static CARD: AtomicU64 = AtomicU64::new(1);
        static SCENE: AtomicU64 = AtomicU64::new(1);
        static ENCODERS: AtomicUsize = AtomicUsize::new(0);
        static WAITING: tokio::sync::Notify = tokio::sync::Notify::const_new();
        static CARWITH: AtomicBool = AtomicBool::new(false);
        static LOST: tokio::sync::Notify = tokio::sync::Notify::const_new();
        static AUTHORIZED: AtomicBool = AtomicBool::new(true);
        struct ReusableMap(AtomicU64);
        impl MapSource for ReusableMap {
            fn sample(&self, request: Sample) -> Option<Vec<u8>> {
                let bytes = if matches!(request, Sample::Next(false, _)) { &[0, 0, 0, 1, 0x41, 0x80][..] } else { SAMPLE };
                let marker = [self.0.load(Ordering::Acquire) as u8, SCENE.load(Ordering::Acquire) as u8];
                Some([bytes, &marker].concat())
            }
            fn is_current(&self) -> bool { self.0.load(Ordering::Acquire) == CARD.load(Ordering::Acquire) }
            fn supports_card_rebind(&self) -> bool { true }
            fn rebind_card(&self, card: u64) -> bool {
                if card == 0 || card != CARD.load(Ordering::Acquire) { return false; }
                self.0.store(card, Ordering::Release);
                true
            }
        }
        let (mut f, info, _main, _main_peer) = fixture_with_live_main(false).await;
        f.session.params.pipeline.lock().control_trace_id = Some(f.session.control.trace_id());
        let video = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let allocated = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("uuid", Value::str(AUX)),
            ("dataPort", Value::int(video.local_addr().unwrap().port().into())),
        ])]))]));
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers, |_| true,
            |_, _, card| {
                ENCODERS.fetch_add(1, Ordering::AcqRel);
                Some(ReusableMap(AtomicU64::new(card)))
            }, || {
                let card = CARD.load(Ordering::Acquire);
                let recovery = if card != 0 { MapRecovery::None }
                    else if CARWITH.load(Ordering::Acquire) { LOST.notify_one(); MapRecovery::CarWithDisplay }
                    else if AUTHORIZED.load(Ordering::Acquire) { MapRecovery::Binding }
                    else { WAITING.notify_one(); MapRecovery::Permission };
                MapStatus { card, ready: card != 0, recovery, scene: SCENE.load(Ordering::Acquire), ..ready_map() }
            });
        assert!(commands.handle("showUI", &command(AUX, MAP_URL)));
        let setup = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
        assert!(setup.first_line.starts_with("SETUP "));
        let setup_body = bplist::parse(&setup.body).unwrap();
        let connection = setup_stream::select(&setup_body, 111, false).unwrap()
            .get("streamConnectionID").and_then(Value::as_int).unwrap();
        let key = airplay::stream_key(f.session.shared.as_ref().unwrap(), connection as u64);
        reply(&mut f.car, &setup, 200, &allocated).await;
        let (mut peer, _) = timeout(Duration::from_secs(2), video.accept()).await.unwrap().unwrap();
        let (header, _) = read_instrument_packet(&mut peer).await;
        assert_eq!(header[4], 1);
        let mut previous_feedback = std::sync::Weak::new();
        for (nonce, (card, scene)) in [(1, 1), (2, 1), (2, 2), (3, 2), (4, 2), (5, 2)].into_iter().enumerate() {
            if card == 5 {
                CARWITH.store(true, Ordering::Release);
                CARD.store(0, Ordering::Release);
                timeout(Duration::from_secs(2), LOST.notified()).await.unwrap();
                tokio::time::pause();
                tokio::time::advance(Duration::from_secs(12)).await;
                tokio::task::yield_now().await;
                tokio::time::resume();
            }
            if card == 4 {
                // Start the 20s clock on the missing-source poll. Only the grant is
                // ready at the boundary. The verified window arrives a tick later.
                tokio::time::pause();
                AUTHORIZED.store(false, Ordering::Release);
                CARD.store(0, Ordering::Release);
                timeout(Duration::from_secs(2), WAITING.notified()).await.unwrap();
                AUTHORIZED.store(true, Ordering::Release);
                tokio::time::advance(MAP_SERVICE_RECOVERY).await;
                tokio::task::yield_now().await;
                tokio::time::advance(Duration::from_millis(500)).await;
                tokio::time::resume();
            }
            if card == 3 {
                // No TEARDOWN, new SETUP or old video while permission and shell recover.
                CARD.store(0, Ordering::Release);
                tokio::select! {
                    _ = tokio::time::sleep(MAP_REBIND_WINDOW + Duration::from_millis(800)) => (),
                    _ = f.car.read_u8() => panic!("control activity while recovering"),
                    _ = peer.read_u8() => panic!("video activity while recovering"),
                }
            }
            CARD.store(card, Ordering::Release);
            SCENE.store(scene, Ordering::Release);
            let (header, body) = read_instrument_packet(&mut peer).await;
            assert_eq!(header[4], 0);
            let plain = crate::crypto::chacha_open(&key, &crate::crypto::nonce64(nonce as u64), &body, &header).unwrap();
            assert_eq!(plain[4] & 31, 5);
            assert_eq!(&plain[plain.len() - 2..], &[card as u8, scene as u8]);
            let current = timeout(Duration::from_secs(1), async {
                loop {
                    let snapshot = f.session.params.pipeline.lock().instrument_video.clone();
                    if snapshot.upgrade().is_some_and(|t| t.source == (card, scene)) { break snapshot; }
                    tokio::task::yield_now().await;
                }
            }).await.unwrap();
            assert!(!previous_feedback.ptr_eq(&current));
            assert!(previous_feedback.upgrade().is_none());
            previous_feedback = current;
        }
        assert_eq!(ENCODERS.load(Ordering::Acquire), 1);
        assert!(timeout(Duration::from_millis(40), f.car.read_u8()).await.is_err());
        // stopUI interrupts a second display loss before its 20s deadline.
        CARD.store(0, Ordering::Release);
        timeout(Duration::from_secs(2), LOST.notified()).await.unwrap();
        assert!(commands.handle("stopUI", &command(AUX, "")));
        let teardown = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
        assert_eq!(teardown.body, stream_body(AUX, None));
        assert!(previous_feedback.upgrade().is_none());
        assert!(timeout(Duration::from_millis(40), peer.read_u8()).await.is_err());
        reply(&mut f.car, &teardown, 200, &[]).await;
        assert_eq!(timeout(Duration::from_secs(2), peer.read(&mut [0])).await.unwrap().unwrap(), 0);
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[tokio::test]
    async fn first_idr_retries_after_three_empty_crops_without_a_keyframe_request() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{net::TcpListener, time::timeout};
        static ENCODERS: AtomicUsize = AtomicUsize::new(0);
        static DRAWS: AtomicUsize = AtomicUsize::new(0);
        struct RecoveringMap;
        impl MapSource for RecoveringMap {
            fn sample(&self, request: Sample) -> Option<Vec<u8>> {
                match request {
                    Sample::First(0) => Some(SAMPLE.to_vec()),
                    Sample::Next(true, 2) if DRAWS.fetch_add(1, Ordering::Relaxed) >= 3 =>
                        Some([SAMPLE, &[42]].concat()),
                    _ => None,
                }
            }
        }
        let (mut f, info, _main, _peer) = fixture_with_live_main(false).await;
        let video = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let allocated = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("uuid", Value::str(AUX)),
            ("dataPort", Value::int(video.local_addr().unwrap().port().into())),
        ])]))]));
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| {
                ENCODERS.fetch_add(1, Ordering::Relaxed);
                Some(RecoveringMap)
            }, ready_map);
        assert!(commands.handle("showUI", &command(AUX, MAP_URL)));
        let setup = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
        let body = bplist::parse(&setup.body).unwrap();
        let connection = setup_stream::select(&body, 111, false).unwrap()
            .get("streamConnectionID").and_then(Value::as_int).unwrap();
        let key = airplay::stream_key(f.session.shared.as_ref().unwrap(), connection as u64);
        // The prepared IDR is now stale. The replacement crop stays blank for one retry burst.
        assert!(commands.handle("showUI", &command(AUX, &format!("{MAP_URL}?showETA=yes"))));
        let start = Instant::now();
        reply(&mut f.car, &setup, 200, &allocated).await;
        let (mut peer, _) = timeout(Duration::from_secs(2), video.accept()).await.unwrap().unwrap();
        assert_eq!(read_instrument_packet(&mut peer).await.0[4], 1);
        let (header, body) = read_instrument_packet(&mut peer).await;
        assert_eq!(header[4], 0);
        let plain = crate::crypto::chacha_open(&key, &crate::crypto::nonce64(0), &body, &header).unwrap();
        assert_eq!(plain[4] & 31, 5);
        assert_eq!(plain.last(), Some(&42));
        assert!(start.elapsed() >= Duration::from_millis(250));
        assert_eq!(DRAWS.load(Ordering::Relaxed), 4);
        assert_eq!(ENCODERS.load(Ordering::Relaxed), 1);
        assert!(commands.handle("stopUI", &command(AUX, "")));
        let teardown = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
        assert_eq!(teardown.body, stream_body(AUX, None));
        reply(&mut f.car, &teardown, 200, &[]).await;
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[tokio::test]
    async fn generic_cluster_retires_an_allocation_without_a_first_idr_and_retries_once() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, net::TcpListener, time::timeout};
        struct NoReplacementIdr;
        impl MapSource for NoReplacementIdr {
            fn sample(&self, request: Sample) -> Option<Vec<u8>> {
                matches!(request, Sample::First(_)).then(|| SAMPLE.to_vec())
            }
        }
        let (mut f, info, _main, _peer) = fixture_with_live_main(false).await;
        let video = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let allocated = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("uuid", Value::str(AUX)),
            ("dataPort", Value::int(i64::from(video.local_addr().unwrap().port()))),
        ])]))]));
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(NoReplacementIdr), ready_map);
        assert!(commands.handle("showUI", &command(AUX, MAP_URL)));
        for _ in 0..2 {
            let setup = read(&mut f.car).await;
            assert!(setup.first_line.starts_with("SETUP "));
            assert!(commands.handle("forceKeyFrame", &command(AUX, "")));
            reply(&mut f.car, &setup, 200, &allocated).await;
            let (_peer, _) = timeout(Duration::from_secs(2), video.accept()).await.unwrap().unwrap();
            let mut ready = [0];
            assert_eq!(timeout(Duration::from_secs(5), f.car.peek(&mut ready)).await
                .expect("unusable first frame must retire the stream").unwrap(), 1);
            let teardown = read(&mut f.car).await;
            assert!(teardown.first_line.starts_with("TEARDOWN "));
            assert!(timeout(Duration::from_millis(150), f.car.read_u8()).await.is_err());
            reply(&mut f.car, &teardown, 200, &[]).await;
        }
        assert!(timeout(Duration::from_millis(1_150), f.car.read_u8()).await.is_err());
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[tokio::test]
    async fn instrument_guidance_and_layout_changes_draw_early_within_display_rate() {
        use crate::screen_resource::tests::{read, reply};
        use std::sync::atomic::AtomicU64;
        use tokio::{io::AsyncReadExt, net::TcpListener, time::timeout};
        static GUIDANCE: AtomicU64 = AtomicU64::new(1);
        struct PresentedMap;
        impl MapSource for PresentedMap {
            fn sample(&self, _: Sample) -> Option<Vec<u8>> { Some(SAMPLE.to_vec()) }
            fn set_presentation(&self, presentation: Presentation) -> bool {
                assert_eq!(presentation.safe, [0, 0, 64, 48]);
                assert_eq!(presentation.background, [0, 0, 64, 48]);
                true
            }
        }
        async fn read_picture(peer: &mut tokio::net::TcpStream) {
            loop {
                let mut header = [0; 128];
                peer.read_exact(&mut header).await.unwrap();
                let mut body = vec![0; u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];
                peer.read_exact(&mut body).await.unwrap();
                if header[4] == 0 { return; }
            }
        }
        let (mut f, info, _main, _peer) = fixture_with_live_main(false).await;
        let video = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let allocated = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("uuid", Value::str(AUX)),
            ("dataPort", Value::int(i64::from(video.local_addr().unwrap().port()))),
        ])]))]));
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(PresentedMap), || MapStatus { guidance: GUIDANCE.load(Ordering::Acquire), ..ready_map() });
        assert!(commands.handle("showUI", &command(AUX, MAP_URL)));
        let setup = read(&mut f.car).await;
        reply(&mut f.car, &setup, 200, &allocated).await;
        let (mut peer, _) = video.accept().await.unwrap();
        timeout(Duration::from_secs(2), read_picture(&mut peer)).await.unwrap();
        for change in 0..2 {
            let started = Instant::now();
            if change == 0 { GUIDANCE.store(2, Ordering::Release); }
            else { assert!(commands.handle("showUI", &command(AUX, &format!("{MAP_URL}?showETA=yes")))); }
            timeout(Duration::from_millis(850), read_picture(&mut peer)).await.expect("changed instrument frame should draw before the regular tick");
            assert!(started.elapsed() >= Duration::from_millis(400), "changes should still respect the frame budget");
        }
        assert!(commands.handle("stopUI", &command(AUX, "")));
        let teardown = read(&mut f.car).await;
        reply(&mut f.car, &teardown, 200, &[]).await;
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[tokio::test]
    async fn instrument_map_keeps_its_socket_across_guidance_and_temporary_capture_loss() {
        use crate::screen_resource::tests::{read, reply};
        use std::sync::atomic::AtomicU64;
        use tokio::{io::AsyncReadExt, net::TcpListener, time::timeout};
        static GUIDANCE: AtomicU64 = AtomicU64::new(1);
        static DRAWS: AtomicUsize = AtomicUsize::new(0);
        static MISSED: AtomicUsize = AtomicUsize::new(0);
        static CLEARED: AtomicBool = AtomicBool::new(false);
        struct DelayedIdr;
        impl MapSource for DelayedIdr {
            fn sample(&self, request: Sample) -> Option<Vec<u8>> {
                let guidance = GUIDANCE.load(Ordering::Acquire);
                if guidance == 4 || guidance == 6 {
                    if matches!(request, Sample::Clear(true)) {
                        CLEARED.store(true, Ordering::Release);
                        return Some(SAMPLE.to_vec());
                    }
                    if guidance == 6 {
                        // The encoder produced bytes, but the underlying map is already stale.
                        std::thread::sleep(Duration::from_millis(1050));
                        return Some(SAMPLE.to_vec());
                    }
                    return None;
                }
                if guidance == 3 &&
                    MISSED.fetch_add(1, Ordering::AcqRel) < 4 {
                    return None;
                }
                match request {
                    Sample::Next(true, _) if DRAWS.fetch_add(1, Ordering::AcqRel) == 0 =>
                        Some(vec![0, 0, 1, 0x41, 9]),
                    _ => Some(SAMPLE.to_vec()),
                }
            }
        }

        let (mut f, info, _main, _peer) = fixture_with_live_main(false).await;
        let video = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let allocated = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("uuid", Value::str(AUX)),
            ("dataPort", Value::int(i64::from(video.local_addr().unwrap().port()))),
        ])]))]));
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(DelayedIdr), || MapStatus { guidance: GUIDANCE.load(Ordering::Acquire), ..ready_map() });
        assert!(commands.handle("showUI", &command(AUX, MAP_URL)));
        let setup = read(&mut f.car).await;
        assert!(setup.first_line.starts_with("SETUP "));
        assert!(commands.handle("showUI", &command(AUX, BMW_MAP_URL)));
        assert!(commands.handle("showUI", &command(AUX, MAP_URL)));
        GUIDANCE.store(2, Ordering::Release);
        reply(&mut f.car, &setup, 200, &allocated).await;
        let (mut peer, _) = timeout(Duration::from_secs(2), video.accept()).await.unwrap().unwrap();
        for opcode in [1, 0] {
            let mut header = [0; 128];
            timeout(Duration::from_secs(2), peer.read_exact(&mut header)).await.unwrap().unwrap();
            assert_eq!(header[4], opcode);
            let mut body = vec![0; u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];
            timeout(Duration::from_secs(2), peer.read_exact(&mut body)).await.unwrap().unwrap();
        }
        assert_eq!(DRAWS.load(Ordering::Acquire), 2);
        GUIDANCE.store(3, Ordering::Release);
        let mut header = [0; 128];
        timeout(Duration::from_secs(4), peer.read_exact(&mut header)).await.unwrap().unwrap();
        assert_eq!(header[4], 0, "the existing stream should resume with the plain map");
        assert_eq!(MISSED.load(Ordering::Acquire), 5);
        let mut body = vec![0; u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];
        peer.read_exact(&mut body).await.unwrap();
        GUIDANCE.store(4, Ordering::Release);
        timeout(Duration::from_secs(6), peer.read_exact(&mut header)).await.unwrap().unwrap();
        assert_eq!(header[4], 0, "prolonged capture loss should clear the last frame");
        assert!(CLEARED.load(Ordering::Acquire));
        body.resize(u32::from_le_bytes(header[..4].try_into().unwrap()) as usize, 0);
        peer.read_exact(&mut body).await.unwrap();
        GUIDANCE.store(5, Ordering::Release);
        timeout(Duration::from_secs(3), peer.read_exact(&mut header)).await.unwrap().unwrap();
        assert_eq!(header[4], 0, "the cleared stream should recover on the same socket");
        body.resize(u32::from_le_bytes(header[..4].try_into().unwrap()) as usize, 0);
        peer.read_exact(&mut body).await.unwrap();
        CLEARED.store(false, Ordering::Release);
        GUIDANCE.store(6, Ordering::Release);
        timeout(Duration::from_secs(6), peer.read_exact(&mut header)).await.unwrap().unwrap();
        assert!(CLEARED.load(Ordering::Acquire), "stale samples must not leave the old map frozen");
        body.resize(u32::from_le_bytes(header[..4].try_into().unwrap()) as usize, 0);
        peer.read_exact(&mut body).await.unwrap();
        GUIDANCE.store(7, Ordering::Release);
        assert_eq!(read_instrument_packet(&mut peer).await.0[4], 0);
        let mut byte = [0];
        assert!(timeout(Duration::from_millis(40), f.car.read(&mut byte)).await.is_err());
        assert!(commands.handle("stopUI", &command(AUX, "")));
        let teardown = timeout(Duration::from_secs(3), read(&mut f.car)).await.unwrap();
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        reply(&mut f.car, &teardown, 200, &[]).await;
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[tokio::test]
    async fn baidu_window_timeouts_drop_the_sample_and_recover_on_the_original_socket() {
        exercise_window_timeouts::<false>().await;
    }

    #[tokio::test]
    async fn carwith_amap_window_timeouts_drop_the_sample_and_recover_on_the_original_socket() {
        exercise_window_timeouts::<true>().await;
    }

    async fn exercise_window_timeouts<const AMAP: bool>() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{net::TcpListener, time::timeout};
        struct WindowMap<const IS_AMAP: bool> {
            gate: Arc<tokio::sync::Semaphore>,
            samples: AtomicUsize,
        }
        impl<const IS_AMAP: bool> MapSource for WindowMap<IS_AMAP> {
            fn supports_card_rebind(&self) -> bool { true }
            fn verification_gate(&self) -> Option<&Arc<tokio::sync::Semaphore>> { Some(&self.gate) }
            fn content_window_required(&self) -> bool { !IS_AMAP }
            fn carwith_amap(&self) -> bool { IS_AMAP }
            fn sample(&self, request: Sample) -> Option<Vec<u8>> {
                let marker = match request {
                    Sample::First(_) => 1,
                    Sample::Next(sync, _) => {
                        if IS_AMAP {
                            assert_eq!(self.gate.available_permits(), 1, "capture queued behind stale verification");
                        }
                        let n = self.samples.fetch_add(1, Ordering::Relaxed);
                        if n < 3 { 9 } else if sync { 2 } else { 8 }
                    }
                    Sample::Clear(_) => 7,
                };
                Some([SAMPLE, &[marker]].concat())
            }
            fn verify_write(&self) -> bool {
                if matches!(self.samples.load(Ordering::Relaxed), 1..=3) {
                    // Three missed 300ms checks exceed the real socket write budget.
                    // A late success for a discarded sample must not authorize the next.
                    std::thread::sleep(Duration::from_millis(if IS_AMAP { 450 } else { 330 }));
                }
                true
            }
        }
        let uuid = if AMAP { BMW_IC_UUID } else { AUX };
        let (mut f, info, _main, _peer) = if AMAP {
            fixture_with_live_main_display(false, uuid, Offer::BmwInstrument).await
        } else { fixture_with_live_main(false).await };
        let video = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let allocated = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("uuid", Value::str(uuid)),
            ("dataPort", Value::int(video.local_addr().unwrap().port().into())),
        ])]))]));
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |display, _, _| {
                if AMAP { assert!(display.bmw_instrument && display.encoder_fps == 5); }
                Some(WindowMap::<AMAP> {
                    gate: Arc::new(tokio::sync::Semaphore::new(1)), samples: AtomicUsize::new(0),
                })
            }, ready_map);
        assert!(commands.handle("showUI", &command(uuid, MAP_URL)));
        let setup = read(&mut f.car).await;
        let body = bplist::parse(&setup.body).unwrap();
        let connection = setup_stream::select(&body, 111, false).unwrap()
            .get("streamConnectionID").and_then(Value::as_int).unwrap();
        let key = airplay::stream_key(f.session.shared.as_ref().unwrap(), connection as u64);
        reply(&mut f.car, &setup, 200, &allocated).await;
        let (mut peer, _) = timeout(Duration::from_secs(2), video.accept()).await.unwrap().unwrap();
        assert_eq!(read_instrument_packet(&mut peer).await.0[4], 1);
        // After one recovery IDR the moving BMW map returns to regular samples
        // with no extra showUI, keyframe or change in the route.
        let expected: &[u8] = if AMAP { &[1, 2, 8, 8] } else { &[1, 2] };
        for (nonce, &marker) in expected.iter().enumerate() {
            let (mut video_byte, mut control) = ([0], [0]);
            tokio::select! {
                result = timeout(Duration::from_secs(5), peer.peek(&mut video_byte)) => assert_eq!(result.unwrap().unwrap(), 1),
                _ = f.car.peek(&mut control) => panic!("window query retired a healthy type 111 connection"),
            }
            let (header, body) = read_instrument_packet(&mut peer).await;
            assert_eq!(header[4], 0);
            let plain = crate::crypto::chacha_open(&key, &crate::crypto::nonce64(nonce as u64), &body, &header).unwrap();
            assert_eq!(plain[4] & 31, 5);
            assert_eq!(plain.last(), Some(&marker));
        }
        assert!(commands.handle("stopUI", &command(uuid, "")));
        let teardown = read(&mut f.car).await;
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        reply(&mut f.car, &teardown, 200, &[]).await;
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[tokio::test]
    async fn switching_to_a_narrow_view_during_clear_redraws_only_the_new_view_on_the_same_socket() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{net::TcpListener, time::timeout};
        static CLEARING: tokio::sync::Notify = tokio::sync::Notify::const_new();
        static RELEASE: std::sync::Mutex<Option<std::sync::mpsc::Receiver<()>>> = std::sync::Mutex::new(None);
        static FIRST_REDRAW: AtomicUsize = AtomicUsize::new(0);
        const STRIP: [i32; 4] = [28, 0, 8, 48];
        struct SwitchingMap {
            narrow: AtomicBool,
            resumed: AtomicBool,
        }
        impl MapSource for SwitchingMap {
            fn supports_card_rebind(&self) -> bool { true }
            fn set_presentation(&self, presentation: Presentation) -> bool {
                self.narrow.store(presentation.safe == STRIP, Ordering::Release);
                true
            }
            fn sample(&self, request: Sample) -> Option<Vec<u8>> {
                let marker = match request {
                    Sample::First(_) => 1,
                    Sample::Next(_, _) if !self.resumed.load(Ordering::Acquire) => return None,
                    Sample::Clear(true) => {
                        let release = RELEASE.lock().unwrap().take().expect("only one clear");
                        CLEARING.notify_one();
                        release.recv_timeout(Duration::from_secs(3)).unwrap();
                        self.resumed.store(true, Ordering::Release);
                        2
                    }
                    Sample::Clear(false) => panic!("map remained bound"),
                    Sample::Next(sync, _) => {
                        let marker = if !self.narrow.load(Ordering::Acquire) { 4 } else if sync { 3 } else { 5 };
                        let _ = FIRST_REDRAW.compare_exchange(0, marker, Ordering::AcqRel, Ordering::Acquire);
                        marker as u8
                    }
                };
                Some([SAMPLE, &[marker]].concat())
            }
        }

        let (mut f, info, _main, _peer) = fixture_with_live_main(false).await;
        let mut panels = f.session.control.cluster_display.get().unwrap().clone();
        let ingress = f.session.control.cluster_ingress();
        panels[0].view_areas = vec![Some(ViewSafeArea { safe: STRIP, background: [0, 0, 64, 48] })];
        ingress.configure_views(&panels);
        let video = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let allocated = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("uuid", Value::str(AUX)),
            ("dataPort", Value::int(video.local_addr().unwrap().port().into())),
        ])]))]));
        let (tx, rx) = std::sync::mpsc::channel();
        *RELEASE.lock().unwrap() = Some(rx);
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(SwitchingMap { narrow: AtomicBool::new(false), resumed: AtomicBool::new(false) }), ready_map);
        assert!(commands.handle("showUI", &command(AUX, MAP_URL)));
        let setup = read(&mut f.car).await;
        let body = bplist::parse(&setup.body).unwrap();
        let connection = setup_stream::select(&body, 111, false).unwrap()
            .get("streamConnectionID").and_then(Value::as_int).unwrap();
        let key = airplay::stream_key(f.session.shared.as_ref().unwrap(), connection as u64);
        reply(&mut f.car, &setup, 200, &allocated).await;
        let (mut peer, _) = timeout(Duration::from_secs(2), video.accept()).await.unwrap().unwrap();
        assert_eq!(read_instrument_packet(&mut peer).await.0[4], 1);
        assert_eq!(read_instrument_packet(&mut peer).await.0[4], 0);
        // Change the viewport inside the real two-second loss path, without
        // relying on a sleep racing either the sampler or the socket.
        timeout(Duration::from_secs(6), CLEARING.notified()).await.unwrap();
        let update = Value::dict(vec![("uuid", Value::str(AUX)), ("viewAreaIndex", Value::int(0))]);
        assert_eq!(ingress.update_area(&update, Instant::now()), Some(true));
        tx.send(()).unwrap();
        let (header, body) = read_instrument_packet(&mut peer).await;
        assert_eq!(header[4], 0);
        let plain = crate::crypto::chacha_open(&key, &crate::crypto::nonce64(1), &body, &header).unwrap();
        assert_eq!(plain[4] & 31, 5);
        assert_eq!(plain.last(), Some(&3), "the old blank must never reach the receiver");
        assert_eq!(FIRST_REDRAW.load(Ordering::Acquire), 3, "only the latest view may consume the first recovery sample");
        assert!(commands.handle("stopUI", &command(AUX, "")));
        let teardown = read(&mut f.car).await;
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        reply(&mut f.car, &teardown, 200, &[]).await;
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[tokio::test]
    async fn expired_write_and_slow_captures_recover_on_a_static_map_without_a_new_selection() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{net::TcpListener, time::timeout};
        struct StaticMap(AtomicUsize);
        impl MapSource for StaticMap {
            fn supports_card_rebind(&self) -> bool { true }
            fn sample(&self, request: Sample) -> Option<Vec<u8>> {
                let marker = match request {
                    Sample::First(_) => 1,
                    Sample::Clear(true) => 2,
                    Sample::Clear(false) => panic!("map remained available"),
                    Sample::Next(sync, _) => match self.0.fetch_add(1, Ordering::Relaxed) {
                        0 => 9, // Expires inside the write permit.
                        1 | 2 => {
                            std::thread::sleep(Duration::from_millis(1050));
                            9
                        }
                        3 => {
                            assert!(sync, "recovery must request a fresh IDR");
                            3
                        }
                        4 => return Some(Vec::new()),
                        5 => {
                            assert!(sync, "an empty sample must not be accepted as a new picture");
                            3
                        }
                        _ => 3, // Identical pixels still produce fresh samples.
                    },
                };
                Some([SAMPLE, &[marker]].concat())
            }
            fn with_frame_write(&self, _: u64, _: u64, _: bool, _: fn() -> MapStatus,
                write: &mut dyn FnMut() -> io::Result<usize>) -> Option<io::Result<usize>> {
                if self.0.load(Ordering::Relaxed) == 1 {
                    std::thread::sleep(Duration::from_millis(1050));
                }
                Some(write())
            }
        }

        let (mut f, info, _main, _peer) = fixture_with_live_main(false).await;
        let video = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let allocated = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("uuid", Value::str(AUX)),
            ("dataPort", Value::int(video.local_addr().unwrap().port().into())),
        ])]))]));
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(StaticMap(AtomicUsize::new(0))), ready_map);
        assert!(commands.handle("showUI", &command(AUX, MAP_URL)));
        let setup = read(&mut f.car).await;
        let body = bplist::parse(&setup.body).unwrap();
        let connection = setup_stream::select(&body, 111, false).unwrap()
            .get("streamConnectionID").and_then(Value::as_int).unwrap();
        let key = airplay::stream_key(f.session.shared.as_ref().unwrap(), connection as u64);
        reply(&mut f.car, &setup, 200, &allocated).await;
        let (mut peer, _) = timeout(Duration::from_secs(2), video.accept()).await.unwrap().unwrap();
        assert_eq!(read_instrument_packet(&mut peer).await.0[4], 1);
        for (nonce, marker) in [1, 2, 3, 3, 3].into_iter().enumerate() {
            let (mut video_byte, mut control_byte) = ([0], [0]);
            tokio::select! {
                result = timeout(Duration::from_secs(7), peer.peek(&mut video_byte)) => assert_eq!(result.unwrap().unwrap(), 1),
                _ = f.car.peek(&mut control_byte) => panic!("type 111 retired before recovery at frame {nonce}"),
            }
            let (header, body) = read_instrument_packet(&mut peer).await;
            assert_eq!(header[4], 0);
            let plain = crate::crypto::chacha_open(&key, &crate::crypto::nonce64(nonce as u64), &body, &header).unwrap();
            assert_eq!(plain[4] & 31, 5);
            assert_eq!(plain.last(), Some(&marker));
        }
        assert!(commands.handle("stopUI", &command(AUX, "")));
        let teardown = read(&mut f.car).await;
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        reply(&mut f.car, &teardown, 200, &[]).await;
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[tokio::test]
    async fn instrument_stream_drains_a_started_frame_after_card_rebind_and_backpressure() {
        use crate::screen_resource::tests::{read, reply};
        use std::{os::fd::AsRawFd, sync::atomic::AtomicU64};
        use tokio::{io::AsyncReadExt, net::{TcpListener, TcpStream, UdpSocket}, time::{sleep, timeout}};
        static CARD: AtomicU64 = AtomicU64::new(1);
        struct BackpressuredSocket;
        impl crate::airplay::SocketProvider for BackpressuredSocket {
            fn open_tcp(&self, host: &str, port: u16, _: u32) -> Option<TcpStream> {
                let socket = std::net::TcpStream::connect((host, port)).ok()?;
                let buffer = 4096i32;
                assert_eq!(unsafe { libc::setsockopt(socket.as_raw_fd(), libc::SOL_SOCKET, libc::SO_SNDBUF,
                    (&buffer as *const i32).cast(), std::mem::size_of_val(&buffer) as libc::socklen_t) }, 0);
                socket.set_nonblocking(true).ok()?;
                TcpStream::from_std(socket).ok()
            }
            fn open_udp(&self, _: &str, _: u16) -> Option<UdpSocket> { None }
        }
        struct LargeMap(u64);
        impl MapSource for LargeMap {
            fn sample(&self, _: Sample) -> Option<Vec<u8>> {
                let mut sample = SAMPLE.to_vec();
                sample.resize(1024 * 1024, 0x55);
                Some(sample)
            }
            fn is_current(&self) -> bool { CARD.load(Ordering::Acquire) == self.0 }
            fn with_frame_write(&self, _: u64, _: u64, _: bool, _: fn() -> MapStatus,
                write: &mut dyn FnMut() -> io::Result<usize>) -> Option<io::Result<usize>> {
                self.is_current().then(write)
            }
        }
        let (mut f, info, _main, _peer) = fixture_with_live_main(false).await;
        Arc::get_mut(&mut f.session).unwrap().factory = Arc::new(BackpressuredSocket);
        let video = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let allocated = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("uuid", Value::str(AUX)),
            ("dataPort", Value::int(i64::from(video.local_addr().unwrap().port()))),
        ])]))]));
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, card| Some(LargeMap(card)),
            || MapStatus { card: CARD.load(Ordering::Acquire), ..ready_map() });
        assert!(commands.handle("showUI", &command(AUX, MAP_URL)));
        let setup = read(&mut f.car).await;
        assert!(setup.first_line.starts_with("SETUP "));
        let body = bplist::parse(&setup.body).unwrap();
        let connection = body.get("streams").unwrap().as_array().unwrap()[0]
            .get("streamConnectionID").unwrap().as_int().unwrap();
        reply(&mut f.car, &setup, 200, &allocated).await;
        let (mut old_peer, _) = timeout(Duration::from_secs(2), video.accept()).await.unwrap().unwrap();
        let mut header = [0_u8; 128];
        timeout(Duration::from_secs(2), old_peer.read_exact(&mut header)).await.unwrap().unwrap();
        assert_eq!(header[4], 1);
        let mut config = vec![0; u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];
        old_peer.read_exact(&mut config).await.unwrap();
        // Allow the normal first-frame window to seal the 1 MiB fixture.
        // The backpressure interval starts when we receive its header.
        timeout(GENERIC_FIRST_IDR_WINDOW, old_peer.read_exact(&mut header)).await
            .expect("missing first IDR header before applying backpressure").unwrap();
        assert_eq!(header[4], 0);
        CARD.store(2, Ordering::Release);
        // Sustain real TCP backpressure past the former 750 ms whole-record deadline.
        sleep(Duration::from_millis(900)).await;
        let mut body = vec![0; u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];
        assert!(body.len() > 1_000_000);
        timeout(Duration::from_secs(2), old_peer.read_exact(&mut body)).await.unwrap()
            .expect("the instrument stream truncated a started frame under backpressure");
        let key = airplay::stream_key(&f.session.shared.unwrap(), connection as u64);
        assert!(crate::crypto::chacha_open(&key, &[0; 12], &body, &header).is_ok());
        let teardown = read(&mut f.car).await;
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        assert!(timeout(Duration::from_millis(40), old_peer.read(&mut header)).await.is_err());
        assert!(timeout(Duration::from_millis(50), f.car.read(&mut header)).await.is_err());
        assert!(commands.handle("stopUI", &command(AUX, "")));
        reply(&mut f.car, &teardown, 200, &[]).await;
        assert_eq!(timeout(Duration::from_secs(2), old_peer.read(&mut header)).await.unwrap().unwrap(), 0);
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[tokio::test]
    async fn generic_cluster_recovers_same_selection_once_after_cleanup_on_receiver_request() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, time::timeout};
        for retry_command in ["showUI", "forceKeyFrame"] {
            let (mut f, info, _main, _peer) = fixture_with_live_main(false).await;
            let mut workers = Vec::new();
            let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
                |_| true, |_, _, _| Some(FixtureMap), ready_map);
            let map = command(AUX, MAP_URL);
            assert!(commands.handle("showUI", &map));
            let setup = read(&mut f.car).await;
            assert!(setup.first_line.starts_with("SETUP "));
            let invalid = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
                ("type", Value::int(111)), ("uuid", Value::str(AUX)), ("dataPort", Value::int(0)),
            ])]))]));
            reply(&mut f.car, &setup, 200, &invalid).await;
            let teardown = read(&mut f.car).await;
            assert!(teardown.first_line.starts_with("TEARDOWN "));
            assert!(commands.handle(retry_command, &map));
            assert!(timeout(Duration::from_millis(120), f.car.read_u8()).await.is_err());
            reply(&mut f.car, &teardown, 200, &[]).await;
            let retry = timeout(Duration::from_secs(2), read(&mut f.car)).await.expect("same selection must recover");
            assert!(retry.first_line.starts_with("SETUP "));
            reply(&mut f.car, &retry, 400, &[]).await;
            assert!(commands.handle(retry_command, &map));
            assert!(timeout(Duration::from_millis(1_150), f.car.read_u8()).await.is_err(), "only one retry per selection and source");
            drop(commands);
            workers.pop().unwrap().await.unwrap();
        }
    }

    #[tokio::test]
    async fn cluster_suggests_again_only_on_replacement_main_before_receiver_stops_map() {
        use crate::screen_resource::tests::read;
        use tokio::{io::AsyncReadExt, time::timeout};
        let (mut f, info, _main, _peer) = fixture_with_live_main(true).await;
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(FixtureMap), ready_map);
        let initial = read(&mut f.car).await;
        assert!(initial.first_line.starts_with("POST /command "));
        let replace_main = || {
            let mut pipeline = f.session.params.pipeline.lock();
            pipeline.main_video_connection.as_mut().unwrap().id += 1;
        };
        replace_main();
        let retry = timeout(Duration::from_secs(2), read(&mut f.car)).await.expect("new main connection needs a suggestion");
        assert_eq!(bplist::parse(&retry.body).unwrap().get("type").and_then(Value::as_str), Some("suggestUI"));
        assert!(timeout(Duration::from_millis(1_150), f.car.read_u8()).await.is_err());
        assert!(commands.handle("stopUI", &command(AUX, "")));
        replace_main();
        assert!(timeout(Duration::from_millis(1_150), f.car.read_u8()).await.is_err(), "stopUI must win over main replacement");
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[test]
    fn unselected_cluster_stop_is_scoped_to_the_suggested_panel() {
        let mut request = Request { suggestion_index: Some(1), ..Default::default() };
        let now = Instant::now();
        let stop = Selection { received_at: now, map_options: None, stop_ui: true };
        assert!(!stop.apply_to_display(0, &mut request));
        assert_eq!(request.selection, 0);
        assert!(stop.apply_to_display(1, &mut request));
        assert_eq!(request.selection, 1);
        assert_eq!(request.display_index, None);
        let show = Selection { received_at: now + Duration::from_millis(1), map_options: Some(0), stop_ui: false };
        assert!(show.apply_to_display(1, &mut request));
        assert!(request.has_live_grant());
    }

    #[tokio::test]
    async fn replacing_a_failed_card_keeps_show_ui_after_its_allocation_is_cleaned() {
        use crate::screen_resource::tests::{read, reply};
        use std::sync::atomic::AtomicU64;
        use tokio::{io::AsyncReadExt, time::timeout};
        static CARD: AtomicU64 = AtomicU64::new(1);
        let (mut f, info, _main, _peer) = fixture_with_live_main(true).await;
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(FixtureMap), || MapStatus { card: CARD.load(Ordering::Acquire), ..ready_map() });
        assert!(read(&mut f.car).await.first_line.starts_with("POST /command "));
        assert!(commands.handle("showUI", &command(AUX, MAP_URL)));
        let setup = read(&mut f.car).await;
        let invalid = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("uuid", Value::str(AUX)), ("dataPort", Value::int(0)),
        ])]))]));
        reply(&mut f.car, &setup, 200, &invalid).await;
        let teardown = read(&mut f.car).await;
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        {
            let ingress = commands.ingress.as_ref().unwrap().state.lock();
            let IngressState::Active { request, .. } = &*ingress else { unreachable!() };
            assert!(request.borrow().has_live_grant(), "the error revoked the peer's showUI");
        }
        reply(&mut f.car, &teardown, 200, &[]).await;
        let mut byte = [0];
        assert!(timeout(Duration::from_millis(1_100), f.car.read(&mut byte)).await.is_err());
        CARD.store(2, Ordering::Release);
        let setup = read(&mut f.car).await;
        assert!(setup.first_line.starts_with("SETUP "));
        reply(&mut f.car, &setup, 400, &[]).await;
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[tokio::test]
    async fn each_new_card_rearms_parked_cleanup_once_in_the_same_navigation_round() {
        use crate::screen_resource::tests::{read, reply};
        use std::sync::atomic::AtomicU64;
        use tokio::{io::AsyncReadExt, time::timeout};
        static CARD: AtomicU64 = AtomicU64::new(1);
        struct CardMap(u64);
        impl MapSource for CardMap {
            fn sample(&self, _: Sample) -> Option<Vec<u8>> { Some(SAMPLE.to_vec()) }
            fn is_current(&self) -> bool { CARD.load(Ordering::Acquire) == self.0 }
        }
        let (mut f, info, _main, _peer) = fixture_with_live_main(false).await;
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, card| Some(CardMap(card)), || {
                let card = CARD.load(Ordering::Acquire);
                MapStatus { card, ready: card != 0, ..ready_map() }
            });
        assert!(commands.handle("showUI", &command(AUX, MAP_URL)));
        let setup = read(&mut f.car).await;
        CARD.store(0, Ordering::Release);
        let allocated = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("uuid", Value::str(AUX)), ("dataPort", Value::int(4400)),
        ])]))]));
        reply(&mut f.car, &setup, 200, &allocated).await;
        let rejected = bplist::encode(&Value::dict(vec![("status", Value::int(17))]));
        for _ in 0..4 {
            let teardown = read(&mut f.car).await;
            assert!(teardown.first_line.starts_with("TEARDOWN "));
            reply(&mut f.car, &teardown, 200, &rejected).await;
        }
        let mut byte = [0];
        assert!(timeout(Duration::from_millis(100), f.car.read(&mut byte)).await.is_err());
        CARD.store(2, Ordering::Release);
        for _ in 0..3 {
            let teardown = read(&mut f.car).await;
            assert!(teardown.first_line.starts_with("TEARDOWN "));
            reply(&mut f.car, &teardown, 200, &rejected).await;
        }
        assert!(timeout(Duration::from_millis(1_200), f.car.read(&mut byte)).await.is_err());
        CARD.store(3, Ordering::Release);
        let teardown = read(&mut f.car).await;
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        assert!(timeout(Duration::from_millis(100), f.car.read(&mut byte)).await.is_err());
        reply(&mut f.car, &teardown, 200, &[]).await;
        let setup = read(&mut f.car).await;
        assert!(setup.first_line.starts_with("SETUP "));
        reply(&mut f.car, &setup, 400, &[]).await;
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[tokio::test]
    async fn an_in_progress_cleanup_batch_does_not_consume_a_later_cards_wakeup() {
        use crate::screen_resource::tests::{read, reply};
        use std::sync::atomic::AtomicU64;
        use tokio::{io::AsyncReadExt, time::timeout};
        static CARD: AtomicU64 = AtomicU64::new(1);
        struct CardMap(u64);
        impl MapSource for CardMap {
            fn sample(&self, _: Sample) -> Option<Vec<u8>> { Some(SAMPLE.to_vec()) }
            fn is_current(&self) -> bool { CARD.load(Ordering::Acquire) == self.0 }
        }
        let (mut f, info, _main, _peer) = fixture_with_live_main(false).await;
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, card| Some(CardMap(card)), || {
                let card = CARD.load(Ordering::Acquire);
                MapStatus { card, ready: card != 0, ..ready_map() }
            });
        assert!(commands.handle("showUI", &command(AUX, MAP_URL)));
        let setup = read(&mut f.car).await;
        CARD.store(0, Ordering::Release);
        let allocated = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("uuid", Value::str(AUX)), ("dataPort", Value::int(4400)),
        ])]))]));
        reply(&mut f.car, &setup, 200, &allocated).await;
        let rejected = bplist::encode(&Value::dict(vec![("status", Value::int(17))]));
        for _ in 0..4 {
            let teardown = read(&mut f.car).await;
            assert!(teardown.first_line.starts_with("TEARDOWN "));
            reply(&mut f.car, &teardown, 200, &rejected).await;
        }
        let mut byte = [0];
        assert!(timeout(Duration::from_millis(100), f.car.read(&mut byte)).await.is_err());
        CARD.store(2, Ordering::Release);
        for attempt in 0..3 {
            let teardown = read(&mut f.car).await;
            assert!(teardown.first_line.starts_with("TEARDOWN "));
            if attempt == 0 { CARD.store(3, Ordering::Release); }
            reply(&mut f.car, &teardown, 200, &rejected).await;
        }
        let teardown = read(&mut f.car).await;
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        assert!(timeout(Duration::from_millis(100), f.car.read(&mut byte)).await.is_err());
        reply(&mut f.car, &teardown, 200, &[]).await;
        let setup = read(&mut f.car).await;
        assert!(setup.first_line.starts_with("SETUP "));
        reply(&mut f.car, &setup, 400, &[]).await;
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[tokio::test]
    async fn first_write_timeout_rebuilds_once_after_cleanup_with_the_same_show_ui() {
        use crate::screen_resource::tests::{read, reply};
        use std::{io::Write, os::fd::AsRawFd, sync::atomic::AtomicUsize};
        use tokio::{io::AsyncReadExt, net::{TcpSocket, TcpStream, UdpSocket}, time::timeout};
        struct PreloadedSocket(AtomicUsize);
        impl crate::airplay::SocketProvider for PreloadedSocket {
            fn open_tcp(&self, host: &str, port: u16, _: u32) -> Option<TcpStream> {
                let mut socket = std::net::TcpStream::connect((host, port)).ok()?;
                let buffer = 4096i32;
                assert_eq!(unsafe { libc::setsockopt(socket.as_raw_fd(), libc::SOL_SOCKET, libc::SO_SNDBUF,
                    (&buffer as *const i32).cast(), std::mem::size_of_val(&buffer) as libc::socklen_t) }, 0);
                socket.set_write_timeout(Some(Duration::from_millis(150))).ok()?;
                // Fill the socket before the instrument sender can write a configuration byte.
                let mut sent = 0;
                while sent < 128 * 1024 {
                    match socket.write(&[0x55; 4096]) {
                        Ok(n) if n > 0 => sent += n,
                        // Android may interrupt a blocking send before the buffer fills.
                        Err(error) if error.kind() == io::ErrorKind::Interrupted => continue,
                        Err(error) if matches!(error.kind(), io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut) => break,
                        result => panic!("unexpected socket preload: {result:?}"),
                    }
                }
                assert!((1..128 * 1024).contains(&sent));
                self.0.store(sent, Ordering::Release);
                socket.set_nonblocking(true).ok()?;
                TcpStream::from_std(socket).ok()
            }
            fn open_udp(&self, _: &str, _: u16) -> Option<UdpSocket> { None }
        }
        let (mut f, info, _main, _peer) = fixture_with_live_main(false).await;
        let factory = Arc::new(PreloadedSocket(AtomicUsize::new(0)));
        Arc::get_mut(&mut f.session).unwrap().factory = factory.clone();
        let socket = TcpSocket::new_v4().unwrap();
        socket.set_recv_buffer_size(4096).unwrap();
        socket.bind("127.0.0.1:0".parse().unwrap()).unwrap();
        let video = socket.listen(2).unwrap();
        let allocated = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("uuid", Value::str(AUX)),
            ("dataPort", Value::int(i64::from(video.local_addr().unwrap().port()))),
        ])]))]));
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(FixtureMap), ready_map);
        assert!(commands.handle("showUI", &command(AUX, MAP_URL)));
        let mut byte = [0];
        for _ in 0..2 {
            let setup = read(&mut f.car).await;
            assert!(setup.first_line.starts_with("SETUP "));
            reply(&mut f.car, &setup, 200, &allocated).await;
            let (mut peer, _) = timeout(Duration::from_secs(2), video.accept()).await.unwrap().unwrap();
            let teardown = read(&mut f.car).await; // Do not drain the video socket until the first write timed out.
            assert!(teardown.first_line.starts_with("TEARDOWN "));
            let mut bytes = vec![0; factory.0.load(Ordering::Acquire)];
            timeout(Duration::from_secs(2), peer.read_exact(&mut bytes)).await.unwrap().unwrap();
            assert!(bytes.iter().all(|byte| *byte == 0x55));
            assert!(timeout(Duration::from_millis(40), peer.read_u8()).await.is_err());
            assert!(timeout(Duration::from_millis(300), f.car.read(&mut byte)).await.is_err());
            reply(&mut f.car, &teardown, 200, &[]).await;
            assert_eq!(timeout(Duration::from_secs(2), peer.read(&mut byte)).await.unwrap().unwrap(), 0);
        }
        assert!(commands.handle("showUI", &command(AUX, MAP_URL)));
        assert!(timeout(Duration::from_millis(1_250), f.car.read(&mut byte)).await.is_err());
        {
            let ingress = commands.ingress.as_ref().unwrap().state.lock();
            let IngressState::Active { request, .. } = &*ingress else { unreachable!() };
            assert!(request.borrow().has_live_grant());
        }
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[test]
    fn duplicate_show_ui_fences_older_stops_without_revising_the_grant() {
        let now = Instant::now();
        let (commands, rx) = test_commands(now);
        let show = command(AUX, BMW_MAP_URL);
        let reordered = command(AUX, "maps:/car/instrumentcluster/map?showETA=yes&showSpeedLimit=no&showCompass=user");
        assert!(commands.handle_test_at("showUI", &show, now + Duration::from_millis(1)));
        let original = rx.borrow().clone();
        assert!(commands.handle_test_at("showUI", &reordered, now + Duration::from_millis(3)));
        assert!(commands.handle_test_at("stopUI", &command(AUX, ""), now + Duration::from_millis(2)));
        let duplicate = rx.borrow().clone();
        assert_eq!(duplicate.show_revision, original.show_revision);
        assert!(Arc::ptr_eq(duplicate.grant.as_ref().unwrap(), original.grant.as_ref().unwrap()));
        let updated = command(AUX, "maps:/car/instrumentcluster/map?showCompass=user&showETA=no&showSpeedLimit=no");
        assert!(commands.handle_test_at("showUI", &updated, now + Duration::from_millis(4)));
        assert_eq!(rx.borrow().show_revision, original.show_revision);
        assert_eq!(rx.borrow().grant_since, original.grant_since);
        assert_ne!(rx.borrow().map_options, original.map_options);
        assert!(Arc::ptr_eq(rx.borrow().grant.as_ref().unwrap(), original.grant.as_ref().unwrap()));
    }

    #[tokio::test]
    async fn replayed_instrument_commands_are_acknowledged_without_reapplying_selection() {
        use crate::screen_resource::tests::read;
        use tokio::{io::AsyncWriteExt, net::{TcpListener, TcpStream}};

        async fn send(peer: &mut TcpStream, kind: &str, cseq: i32) {
            let Value::Dict(mut fields) = command(AUX, MAP_URL) else { unreachable!() };
            fields.push((Value::str("type"), Value::str(kind)));
            let body = bplist::encode(&Value::Dict(fields));
            let mut wire = format!("POST /command RTSP/1.0\r\nCSeq: {cseq}\r\nContent-Length: {}\r\n\r\n", body.len()).into_bytes();
            wire.extend_from_slice(&body);
            peer.write_all(&wire).await.unwrap();
            let ack = read(peer).await;
            assert_eq!(ack.cseq(), Some(cseq));
            assert_eq!(ack.status(), 200);
        }

        let (mut f, info, _main, _peer) = fixture_with_live_main(false).await;
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut event_peer, _) = listener.accept().await.unwrap();
        let (r, w) = socket.into_split();
        let (_event, _inbound) = f.session.control.spawn_event(r, w, None, Arc::new(|_, _| {}));
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| None::<FixtureMap>, ready_map);
        let current = || {
            let state = commands.ingress.as_ref().unwrap().state.lock();
            let IngressState::Active { request, .. } = &*state else { unreachable!() };
            let selection = request.borrow();
            (selection.has_live_grant(), selection.show_revision, selection.selection)
        };

        send(&mut event_peer, "showUI", 17).await;
        assert!(current().0);
        send(&mut event_peer, "stopUI", 18).await;
        let stopped = current();
        assert!(!stopped.0);
        send(&mut event_peer, "showUI", 17).await;
        assert_eq!(current(), stopped);

        send(&mut f.car, "showUI", 17).await;
        let granted = current();
        assert!(granted.0);
        assert_ne!(granted.1, stopped.1);
        send(&mut event_peer, "stopUI", 18).await;
        assert_eq!(current(), granted);

        send(&mut event_peer, "stopUI", 90).await;
        let stopped = current();
        assert!(!stopped.0);
        send(&mut event_peer, "showUI", 17).await;
        assert_eq!(current(), stopped, "a CSeq outside the replay window must stay retired");
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[test]
    fn repeated_show_ui_does_not_drop_keyframe_for_the_current_grant() {
        let now = Instant::now();
        let (commands, rx) = test_commands(now);
        let show = command(AUX, BMW_MAP_URL);
        let keyframe = command(AUX, "");
        assert!(commands.handle_test_at("showUI", &show, now + Duration::from_millis(1)));
        assert!(commands.handle_test_at("showUI", &show, now + Duration::from_millis(3)));
        assert!(commands.dispatch("forceKeyFrame", &keyframe, now + Duration::from_millis(2)));
        assert_eq!(rx.borrow().keyframe, 1);

        assert!(commands.handle_test_at("stopUI", &command(AUX, ""), now + Duration::from_millis(4)));
        assert!(commands.handle_test_at("showUI", &show, now + Duration::from_millis(5)));
        assert_eq!(rx.borrow().keyframe_baseline, 1);
        assert!(commands.dispatch("forceKeyFrame", &keyframe, now + Duration::from_millis(3)));
        assert_eq!(rx.borrow().keyframe, 1);
        assert!(commands.dispatch("forceKeyFrame", &keyframe, now + Duration::from_millis(6)));
        assert_eq!(rx.borrow().keyframe, 2);
    }

    #[test]
    fn projected_rejection_budget_follows_selection_not_the_sampled_window() {
        let start = Instant::now();
        let ingress = Arc::new(Ingress::default());
        let rx = ingress.attach(BMW_IC_UUID.into(), start, Request::default());
        let commands = Commands { ids: vec![BMW_IC_UUID.into()], ingress: Some(ingress) };
        let show = command(BMW_IC_UUID, BMW_MAP_URL);
        let map = MapStatus { content_window: true, ..ready_map() };
        let mut wait = LateMapWindow::default();
        assert!(commands.handle_test_at("showUI", &show, start));
        let first = rx.borrow().clone();
        assert!(wait.retry_rejected(&first, map.round));
        let at = start + BMW_FIRST_IDR_WINDOW;
        assert!(commands.handle_test_at("showUI", &show, at));
        let next_card = MapStatus { card: 2, ..map };
        assert!(wait.deadline(&rx.borrow(), next_card, 1, at).is_some());
        assert!(!wait.retry_rejected(&rx.borrow(), map.round));
        assert_eq!(wait.deadline(&rx.borrow(), map, 1, at), None);
        assert!(commands.handle_test_at("stopUI", &command(BMW_IC_UUID, ""), at));
        assert!(commands.handle_test_at("showUI", &show, at + Duration::from_millis(1)));
        assert!(!wait.retry_rejected(&first, map.round));
        assert!(wait.retry_rejected(&rx.borrow(), map.round));
        wait.allocated(rx.borrow().show_revision, 1, map.round, None);
        assert!(!wait.retry_rejected(&rx.borrow(), map.round));
    }

    #[tokio::test]
    async fn rejected_projected_setup_retries_once_even_across_duplicate_shows() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, time::timeout};
        let (mut f, _, _main, _peer) = fixture_with_live_main_display(false, BMW_IC_UUID, Offer::AwaitingDisplays).await;
        let displays = f.session.control.cluster_display.get().unwrap().clone();
        let (selection, rx) = watch::channel(Request {
            grant: Some(Arc::new(AtomicBool::new(true))), display_index: Some(0), show_revision: 1,
            grant_since: Some(Instant::now()), map_options: Some(0), ..Default::default()
        });
        let worker = tokio::spawn(run(displays, f.session.clone(), rx, |_, _, _| Some(FixtureMap),
            || MapStatus { content_window: true, ..ready_map() }, None, false));
        let first = read(&mut f.car).await;
        assert!(first.first_line.starts_with("SETUP "));
        selection.send_modify(|r| r.grant_since = Some(Instant::now() - Duration::from_secs(5)));
        reply(&mut f.car, &first, 455, &[]).await;
        let retry = timeout(Duration::from_secs(2), read(&mut f.car)).await.unwrap();
        assert!(retry.first_line.starts_with("SETUP "));
        assert_ne!(retry.cseq(), first.cseq());
        selection.send_modify(|r| { r.request_first_idr_recovery(Instant::now()); });
        reply(&mut f.car, &retry, 455, &[]).await;
        assert!(timeout(Duration::from_millis(750), f.car.read_u8()).await.is_err());
        worker.abort();
    }

    #[tokio::test]
    async fn delayed_baidu_display_delivers_config_and_idr_without_a_second_show() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, net::TcpListener, time::timeout};
        let (mut f, _, _main, _peer) = fixture_with_live_main_display(false, BMW_IC_UUID, Offer::AwaitingDisplays).await;
        let displays = f.session.control.cluster_display.get().unwrap().clone();
        let video = TcpListener::bind("127.0.0.1:0").await.unwrap();
        // Use an already expired grant and signal the first observation instead
        // of sleeping across a three-second deadline on a loaded test runner.
        static OBSERVED: tokio::sync::Notify = tokio::sync::Notify::const_new();
        static READY: AtomicBool = AtomicBool::new(false);
        fn status() -> MapStatus {
            if READY.load(Ordering::Acquire) { return MapStatus { content_window: true, ..ready_map() }; }
            OBSERVED.notify_one();
            MapStatus { ready: false, card: 0, recovery: MapRecovery::CarWithDisplay, ..ready_map() }
        }
        let (selection, rx) = watch::channel(Request {
            grant: Some(Arc::new(AtomicBool::new(true))), display_index: Some(0), show_revision: 1,
            grant_since: Some(Instant::now() - Duration::from_secs(6)), map_options: Some(0), ..Default::default()
        });
        let worker = tokio::spawn(run(displays, f.session.clone(), rx, |_, _, _| Some(FixtureMap), status, None, false));
        timeout(Duration::from_secs(2), OBSERVED.notified()).await.unwrap();
        // Only the discovery timer may wake the worker. Resume real time for TCP.
        tokio::time::pause();
        READY.store(true, Ordering::Release);
        tokio::time::advance(Duration::from_millis(1001)).await;
        tokio::time::resume();
        let setup = read(&mut f.car).await;
        assert!(setup.first_line.starts_with("SETUP "));
        assert!(selection.borrow().first_idr_recovery_request.is_none());
        let allocated = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("uuid", Value::str(BMW_IC_UUID)),
            ("dataPort", Value::int(i64::from(video.local_addr().unwrap().port()))),
        ])]))]));
        reply(&mut f.car, &setup, 200, &allocated).await;
        let (mut socket, _) = timeout(Duration::from_secs(2), video.accept()).await.unwrap().unwrap();
        for opcode in [1, 0] {
            let mut header = [0; 128];
            timeout(Duration::from_secs(2), socket.read_exact(&mut header)).await.unwrap().unwrap();
            assert_eq!(header[4], opcode);
            let mut body = vec![0; u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];
            timeout(Duration::from_secs(2), socket.read_exact(&mut body)).await.unwrap().unwrap();
            assert!(!body.is_empty());
        }
        assert!(timeout(Duration::from_millis(150), f.car.read_u8()).await.is_err());
        worker.abort();
    }

    #[test]
    fn early_show_recovers_only_the_waiting_baidu_window_once() {
        let start = Instant::now();
        let ingress = Arc::new(Ingress::default());
        let rx = ingress.attach(BMW_IC_UUID.into(), start, Request::default());
        let commands = Commands { ids: vec![BMW_IC_UUID.into()], ingress: Some(ingress) };
        let show = command(BMW_IC_UUID, BMW_MAP_URL);
        assert!(commands.handle_test_at("showUI", &show, start));
        let first = rx.borrow().clone();
        let missing = MapStatus { card: 0, ready: false, recovery: MapRecovery::CarWithDisplay, ..ready_map() };
        let baidu = MapStatus { content_window: true, ..ready_map() };
        let at = start + BMW_FIRST_IDR_WINDOW;
        let mut wait = LateMapWindow::default();
        assert_eq!(wait.deadline(&first, baidu, 11, at), None);
        wait.observe(&first, Some(missing));
        assert_eq!(wait.deadline(&first, ready_map(), 11, at), None);
        assert_eq!(wait.deadline(&first, baidu, 11, at - Duration::from_millis(1)), None);
        assert_eq!(wait.deadline(&first, MapStatus { round: 2, ..baidu }, 11, at), None);
        let end = at + BMW_FIRST_IDR_WINDOW;
        assert_eq!(wait.deadline(&first, baidu, 11, at), Some(end));
        // Both a missing sample and a veto before SETUP leave discovery armed.
        wait.observe(&first, Some(missing));
        assert_eq!(wait.window, None);
        assert_eq!(wait.consumed, None);
        let at = end + Duration::from_millis(1);
        let end = at + BMW_FIRST_IDR_WINDOW;
        assert_eq!(wait.deadline(&first, baidu, 11, at), Some(end));
        wait.allocated(first.show_revision, 11, baidu.round, Some(end));
        assert!(commands.handle_test_at("showUI", &show, at + Duration::from_millis(1)));
        assert_eq!(wait.deadline(&rx.borrow(), baidu, 11, at + Duration::from_secs(1)), Some(end));
        assert_eq!(wait.deadline(&first, baidu, 12, at), None);
        assert_eq!(wait.deadline(&first, ready_map(), 11, at), None);
        wait.observe(&first, Some(missing));
        assert_eq!(wait.deadline(&first, baidu, 11, end), None);
        assert!(commands.handle_test_at("stopUI", &command(BMW_IC_UUID, ""), end));
        assert!(commands.handle_test_at("showUI", &show, end + Duration::from_millis(1)));
        let second = rx.borrow().clone();
        let limit = second.grant_since.unwrap() + MAP_SERVICE_RECOVERY;
        assert_eq!(wait.deadline(&first, baidu, 11, at), None);
        assert_eq!(wait.deadline(&second, baidu, 11, limit), None);
        wait.observe(&second, Some(missing));
        assert_eq!(wait.deadline(&second, baidu, 11, limit + Duration::from_millis(1)), None);
        assert_eq!(wait.deadline(&second, baidu, 11, limit), Some(limit + BMW_FIRST_IDR_WINDOW));
        second.first_idr_written.store(true, Ordering::Release);
        assert_eq!(wait.deadline(&second, baidu, 11, limit), None);
    }

    #[test]
    fn projected_map_after_discovery_timeout_needs_one_fresh_receiver_request() {
        let start = Instant::now();
        let ingress = Arc::new(Ingress::default());
        let rx = ingress.attach(BMW_IC_UUID.into(), start, Request::default());
        let commands = Commands { ids: vec![BMW_IC_UUID.into()], ingress: Some(ingress.clone()) };
        let show = command(BMW_IC_UUID, BMW_MAP_URL);
        assert!(commands.handle_test_at("showUI", &show, start));
        let mut wait = LateMapWindow::default();
        let missing = MapStatus { card: 0, ready: false, recovery: MapRecovery::CarWithDisplay, ..ready_map() };
        let map = MapStatus { content_window: true, ..ready_map() };
        wait.observe(&rx.borrow(), Some(missing));
        assert!(commands.handle_test_at("showUI", &show, start + BMW_FIRST_IDR_WINDOW));
        let at = start + MAP_SERVICE_RECOVERY + Duration::from_secs(1);
        assert_eq!(wait.deadline(&rx.borrow(), map, 1, at), None);
        ingress.keyframe(BMW_IC_UUID, at);
        let end = at + BMW_FIRST_IDR_WINDOW;
        assert_eq!(wait.deadline(&rx.borrow(), map, 1, at), Some(end));
        wait.allocated(rx.borrow().show_revision, 1, map.round, Some(end));
        assert!(commands.handle_test_at("showUI", &show, at + Duration::from_secs(1)));
        assert_eq!(wait.deadline(&rx.borrow(), map, 1, at + Duration::from_secs(1)), Some(end));
        assert_eq!(wait.deadline(&rx.borrow(), map, 2, at), None);
        assert_eq!(wait.deadline(&rx.borrow(), map, 1, end), None);
        assert!(commands.handle_test_at("stopUI", &command(BMW_IC_UUID, ""), end));
        assert!(commands.handle_test_at("showUI", &show, end + Duration::from_secs(1)));
        assert!(rx.borrow().late_map_request.is_none());
        wait.observe(&rx.borrow(), Some(missing));
        let again = end + MAP_SERVICE_RECOVERY + Duration::from_secs(2);
        assert!(commands.handle_test_at("showUI", &show, again));
        assert_eq!(wait.deadline(&rx.borrow(), map, 2, again), Some(again + BMW_FIRST_IDR_WINDOW));
    }

    #[test]
    fn bmw_new_show_can_request_one_recovery_without_extending_the_original_deadline() {
        let now = Instant::now();
        let ingress = Arc::new(Ingress::default());
        let rx = ingress.attach(BMW_IC_UUID.into(), now, Request::default());
        let commands = Commands { ids: vec![BMW_IC_UUID.into()], ingress: Some(ingress) };
        let show = command(BMW_IC_UUID, MAP_URL);
        assert!(commands.handle_test_at("showUI", &show, now));
        let expired = now + BMW_FIRST_IDR_WINDOW;
        assert!(commands.handle_test_at("showUI", &show, expired - Duration::from_millis(1)));
        assert_eq!(rx.borrow().first_idr_recovery_request, None);
        assert!(commands.handle_test_at("showUI", &show, expired));
        assert_eq!(rx.borrow().first_idr_recovery_request, Some(expired));
        assert!(commands.handle_test_at("showUI", &show, expired + Duration::from_secs(1)));
        assert_eq!(rx.borrow().grant_since, Some(now));
        assert_eq!(rx.borrow().first_idr_recovery_request, Some(expired));
    }

    #[test]
    fn equivalent_top_and_nested_map_urls_advance_selection_order_together() {
        let now = Instant::now();
        let (commands, rx) = test_commands(now);
        let both_urls = |top: &str| Value::dict(vec![
            ("url", Value::str(top)),
            ("params", Value::dict(vec![("uuid", Value::str(AUX)), ("url", Value::str(BMW_MAP_URL))])),
        ]);
        assert!(commands.handle_test_at("showUI", &command(AUX, BMW_MAP_URL), now + Duration::from_millis(1)));
        let original = rx.borrow().show_revision;
        let reordered = both_urls("maps:/car/instrumentcluster/map?showETA=yes&showSpeedLimit=no&showCompass=user");
        assert!(commands.handle_test_at("showUI", &reordered, now + Duration::from_millis(3)));
        let stop = command(AUX, "");
        assert!(commands.handle_test_at("stopUI", &stop, now + Duration::from_millis(2)));
        assert!(rx.borrow().has_live_grant());
        assert_eq!(rx.borrow().show_revision, original);

        let conflicting = both_urls("maps:/car/instrumentcluster/map?showETA=no&showSpeedLimit=no&showCompass=user");
        assert!(commands.handle_test_at("showUI", &conflicting, now + Duration::from_millis(5)));
        assert!(commands.handle_test_at("stopUI", &stop, now + Duration::from_millis(4)));
        assert!(!rx.borrow().has_live_grant());
    }

    #[tokio::test]
    async fn a_queued_suggestion_or_setup_is_withdrawn_before_the_first_byte() {
        use tokio::{io::AsyncReadExt, time::timeout};
        for (suggest, revoked_by) in [
            (true, "stopUI"), (true, "shutdown"), (true, "main replacement"),
            (false, "stopUI"), (false, "shutdown"), (false, "main replacement"),
        ] {
            let (mut f, info, _main, _peer) = fixture_with_live_main(suggest).await;
            let channel = f.session.control.clone();
            let writer = channel.hold_writer_for_test().await;
            let before = channel.last_cseq_for_test();
            let mut workers = Vec::new();
            let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
                |_| true, |_, _, _| Some(FixtureMap), ready_map);
            if !suggest { assert!(commands.handle("showUI", &command(AUX, BMW_MAP_URL))); }
            timeout(Duration::from_secs(2), async {
                while channel.last_cseq_for_test() == before { tokio::task::yield_now().await; }
            }).await.unwrap();
            match revoked_by {
                "stopUI" => assert!(commands.handle("stopUI", &command(AUX, ""))),
                "shutdown" => f.session.shutdown.request(true),
                _ => f.session.params.pipeline.lock().main_video_connection = None,
            }
            drop(writer);
            let mut byte = [0];
            assert!(timeout(Duration::from_millis(150), f.car.read(&mut byte)).await.is_err(),
                "old request reached the wire: suggest={suggest} revoked_by={revoked_by}");
            assert!(!channel.is_closed());
            drop(commands);
            workers.pop().unwrap().await.unwrap();
        }
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn suggestion_samples_the_route_after_acquiring_the_main_write_guard() {
        use std::sync::atomic::AtomicUsize;
        use tokio::{io::AsyncReadExt, time::timeout};
        static READS: AtomicUsize = AtomicUsize::new(0);
        static READY: AtomicBool = AtomicBool::new(true);
        let (mut f, info, _main, _peer) = fixture_with_live_main(true).await;
        let channel = f.session.control.clone();
        let writer = channel.hold_writer_for_test().await;
        let before = channel.last_cseq_for_test();
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(FixtureMap), || {
                let ready = READY.load(Ordering::Acquire);
                READS.fetch_add(1, Ordering::Release);
                if ready { ready_map() } else { MapStatus::default() }
            });
        timeout(Duration::from_secs(2), async {
            while channel.last_cseq_for_test() == before { tokio::task::yield_now().await; }
        }).await.unwrap();
        {
            let _main = f.session.params.pipeline.lock();
            drop(writer);
            // The write task is waiting for this lock. Keep the bounded wait off Tokio's timer driver.
            let deadline = Instant::now() + Duration::from_millis(100);
            while READS.load(Ordering::Acquire) < 2 && Instant::now() < deadline {
                std::thread::sleep(Duration::from_millis(1));
            }
            READY.store(false, Ordering::Release);
        }
        let mut byte = [0];
        assert!(timeout(Duration::from_millis(150), f.car.read(&mut byte)).await.is_err());
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    fn instrument_connection(msg: &crate::rtsp::RtspMessage) -> i64 {
        let body = bplist::parse(&msg.body).unwrap();
        setup_stream::select(&body, 111, false).unwrap().get("streamConnectionID").unwrap().as_int().unwrap()
    }

    fn instrument_allocation(uuid: &str, id: i64, video: &tokio::net::TcpListener) -> Vec<u8> {
        bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("uuid", Value::str(uuid)), ("streamConnectionID", Value::int(id)),
            ("dataPort", Value::int(video.local_addr().unwrap().port().into())),
        ])]))]))
    }

    #[test]
    fn id85_delivery_grace_is_bounded_and_never_revives_late_setup() {
        let start = Instant::now();
        let deadline = start + BMW_FIRST_IDR_WINDOW;
        let at = |ms| start + Duration::from_millis(ms);
        for (ack, ready, expected) in [(0, 1, 3000), (2000, 2500, 3000), (2100, 2900, 3400),
            (2600, 2600, 3100), (2999, 2999, 3499), (2999, 3001, 3500),
            (2999, 3600, 3500), (3000, 3000, 3000), (3001, 3002, 3000)] {
            assert_eq!(id85_delivery_deadline(Some(deadline), at(ack), at(ready)), Some(at(expected)));
        }
    }

    #[test]
    fn id85_map_return_keeps_a_live_frame_budget_inside_the_original_window() {
        let start = Instant::now();
        let end = start + BMW_FIRST_IDR_WINDOW;
        for (ack_ms, hold_ms) in [(0, 500), (2000, 500), (2001, 499), (2250, 250),
            (2499, 1), (2500, 0), (2600, 0), (3000, 0), (3100, 0)] {
            let ack = start + Duration::from_millis(ack_ms);
            assert_eq!(id85_return_hold(ack, Some(end)), Duration::from_millis(hold_ms));
            let (prepare, send) = id85_return_schedule(ack, Some(end));
            assert_eq!(send, ack + Duration::from_millis(hold_ms));
            assert_eq!(prepare, ack + Duration::from_millis(hold_ms.saturating_sub(250)));
        }
    }

    #[tokio::test]
    async fn id85_map_return_requires_an_explicit_stop_of_the_current_ic_grant() {
        use crate::screen_resource::tests::Fixture;
        let mut f = Fixture::new(crate::modes::Modes::initial()).await;
        let session = Arc::get_mut(&mut f.session).unwrap();
        let ic = declared(vec![display(110, MAIN), display(111, BMW_IC_UUID)]).unwrap();
        let other = declared(vec![display(110, MAIN), display(111, AUX)]).unwrap();
        let ingress = Ingress::default();
        let now = Instant::now();
        let request = ingress.attach(BMW_IC_UUID.into(), now, Request::default());
        let select = |ms, kind, target, url| {
            ingress.queue(kind, &command(target, url), now + Duration::from_millis(ms), || true);
        };
        select(1, "stopUI", BMW_IC_UUID, "");
        select(2, "showUI", BMW_IC_UUID, MAP_URL);
        select(3, "stopUI", BMW_STAGE_UUID, "");
        assert!(!request.borrow().delay_map_return(&ic, session));
        select(4, "showUI", BMW_IC_UUID, "maps:/car/instrumentcluster/instructioncard");
        select(5, "showUI", BMW_IC_UUID, MAP_URL);
        assert!(!request.borrow().delay_map_return(&ic, session));
        select(6, "stopUI", BMW_IC_UUID, "");
        select(7, "stopUI", BMW_IC_UUID, "");
        select(8, "showUI", BMW_IC_UUID, INSTRUMENT_ROOT);
        select(9, "showUI", BMW_IC_UUID, BMW_MAP_URL);
        select(7, "stopUI", BMW_IC_UUID, "");
        assert!(request.borrow().delay_map_return(&ic, session));
        assert!(!request.borrow().delay_map_return(&other, session));
        for (field, name) in [("name", "WinPlay"), ("model", "DiPlay")] {
            let info = Value::dict(vec![(field, Value::str(name))]);
            session.software_receiver = airplay::effective_desktop(&session.params, &info);
            assert!(session.software_receiver && !session.params.desktop_receiver);
            assert!(!request.borrow().delay_map_return(&ic, session));
        }
        session.software_receiver = false;
        for (profile, skip, desktop) in [
            ("bmw_id85", true, false), ("bmw_id85", false, true),
            ("bmw_id9", false, false), ("generic", false, false),
        ] {
            session.params.head_unit_profile = profile.into();
            session.params.skip_bluetooth_handoff = skip;
            session.params.desktop_receiver = desktop;
            assert!(!request.borrow().delay_map_return(&ic, session));
            assert!(!request.borrow().id85_first_delivery(&ic, session));
        }
        session.params.head_unit_profile = "bmw_id85".into();
        request.borrow().first_idr_written.store(true, Ordering::Release);
        assert!(!request.borrow().delay_map_return(&ic, session));
    }

    #[test]
    fn id85_replay_needs_an_unambiguous_known_mgu_in_this_session() {
        for model in ["MGU-55", "MGU-86", "MGU-55-BMW", "MGU-86-BMW"] {
            assert!(id85_replay_receiver(&Value::dict(vec![("model", Value::str(model))])));
        }
        for model in ["MGU", "MGU-550", "MGU-86x", "MGU-81", "IDC23-U12-BMW-26-11", "WinPlay"] {
            assert!(!id85_replay_receiver(&Value::dict(vec![("model", Value::str(model))])));
        }
        for other in [("model", "MGU-55"), ("manufacturer", "Other"), ("name", "DiPlay")] {
            assert!(!id85_replay_receiver(&Value::dict(vec![
                ("model", Value::str("MGU-86")), (other.0, Value::str(other.1))])));
        }
        assert!(!id85_replay_receiver(&Value::dict(vec![
            ("model", Value::str("MGU-55")), ("manufacturer", Value::str("BMW")), ("manufacturer", Value::str("Other"))])));
        assert!(!id85_replay_receiver(&Value::Null));
    }

    #[test]
    fn id85_return_replay_starts_at_the_live_write_and_consumes_only_one_committed_config() {
        let first = Instant::now();
        let end = first + Duration::from_secs(1);
        let mut replay = Id85ReturnReplay::AwaitingFirst;
        assert!(!replay.due(end));
        replay.first_written(first);
        replay.first_written(first + Duration::from_millis(900));
        assert!(!replay.due(end - Duration::from_nanos(1)));
        assert!(replay.due(end));
        let write = end + Duration::from_millis(100);
        assert_eq!(replay.config_written(write, None), None);
        assert_eq!(replay.config_written(write, Some(end)), None, "an earlier AU does not consume replay");
        assert!(replay.due(write));
        assert_eq!(replay.config_written(write, Some(write)), Some(Duration::from_millis(1100)));
        replay.first_written(write);
        assert!(!replay.due(write + Duration::from_secs(2)));
        assert!(replay.config_written(write, Some(write)).is_none());
    }

    #[tokio::test]
    async fn id85_map_return_holds_config_repeats_on_the_same_socket_and_cancels_stale_holds() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, net::TcpListener, time::timeout};
        type DrawGate = (tokio::sync::oneshot::Sender<()>, std::sync::mpsc::Receiver<()>);
        static BLOCK_DRAW: std::sync::Mutex<Option<DrawGate>> = std::sync::Mutex::new(None);
        static SLOW_IDR: AtomicBool = AtomicBool::new(false);
        struct TaggedMap;
        impl MapSource for TaggedMap {
            fn sample(&self, request: Sample) -> Option<Vec<u8>> {
                let mut frame = SAMPLE.to_vec();
                frame.push(match request {
                    Sample::First(_) => 0x11,
                    Sample::Next(true, CHECK_ENCODED_IDR) => 0x44,
                    Sample::Next(true, _) => {
                        let gate = BLOCK_DRAW.lock().unwrap().take();
                        if let Some((started, release)) = gate {
                            let _ = started.send(());
                            let _ = release.recv_timeout(Duration::from_secs(6));
                            0x33
                        } else {
                            if SLOW_IDR.swap(false, Ordering::AcqRel) {
                                std::thread::sleep(Duration::from_millis(300));
                            }
                            0x22
                        }
                    },
                    Sample::Next(false, _) => return Some(vec![0,0,0,1,0x41,0x80]),
                    Sample::Clear(_) => panic!("no source loss"),
                });
                Some(frame)
            }
        }
        let (mut f, mut info, _main, _peer) = fixture_with_live_main_display(false, BMW_IC_UUID, Offer::BmwInstrument).await;
        let Value::Dict(fields) = &mut info else { unreachable!() };
        fields.push((Value::str("model"), Value::str("MGU-86")));
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(TaggedMap), ready_map);
        let video = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let show = command(BMW_IC_UUID, MAP_URL);
        let limit = Duration::from_secs(3);
        assert!(commands.handle("showUI", &show));
        let mut release_old = None;
        for round in 0..6 {
            let setup = timeout(limit, read(&mut f.car)).await.unwrap();
            assert!(setup.first_line.starts_with("SETUP "));
            let conn = instrument_connection(&setup);
            let allocation = instrument_allocation(BMW_IC_UUID, conn, &video);
            let drawing = if round == 2 {
                let (started, drawing) = tokio::sync::oneshot::channel();
                let (release, wait) = std::sync::mpsc::channel();
                *BLOCK_DRAW.lock().unwrap() = Some((started, wait));
                release_old = Some(release);
                Some(drawing)
            } else { None };
            let sent = Instant::now();
            reply(&mut f.car, &setup, 200, &allocation).await;
            let (mut peer, _) = timeout(limit, video.accept()).await.unwrap().unwrap();
            if round == 3 {
                // The new socket must already be connected when the old Binder call returns.
                release_old.take().unwrap().send(()).unwrap();
            }
            if round > 0 && round != 4 {
                // Exercise duplicate shows inside the hold, after the sender has
                // connected. Then withdraw, keep showing, or disconnect respectively.
                assert!(timeout(Duration::from_millis(150), peer.read_u8()).await.is_err());
                for _ in 0..3 { assert!(commands.handle("showUI", &show)); }
            }
            if round == 5 {
                f.session.control.close();
                assert_eq!(timeout(limit, peer.read(&mut [0])).await.unwrap().unwrap(), 0);
                break;
            }
            // Withdraw once before pre-roll and once while the live sample is blocked.
            if let Some(drawing) = drawing {
                timeout(limit, drawing).await.unwrap().unwrap();
            } else if round != 1 {
                assert!(commands.handle("showUI", &show));
                assert_eq!(read_instrument_packet(&mut peer).await.0[4], 1);
                if round == 3 { assert!(sent.elapsed() >= Duration::from_millis(500)); }
                let (header, body) = read_instrument_packet(&mut peer).await;
                assert_eq!(header[4], 0);
                let key = airplay::stream_key(f.session.shared.as_ref().unwrap(), conn as u64);
                let frame = crate::crypto::chacha_open(&key, &crate::crypto::nonce64(0), &body, &header).unwrap();
                assert_eq!(frame[4] & 31, 5);
                assert_eq!(*frame.last().unwrap(), if round == 0 { 0x11 } else { 0x22 });
                let (header, body) = read_instrument_packet(&mut peer).await;
                assert_eq!(header[4], 0);
                let next = crate::crypto::chacha_open(&key, &crate::crypto::nonce64(1), &body, &header).unwrap();
                assert_eq!(next[4] & 31, 1, "duplicate show must not send another IDR");
                if round == 3 {
                    // Deltas keep flowing while the original socket waits. Even
                    // repeated requests must neither restart nor multiply replay.
                    timeout(limit, async {
                        let mut nonce = 2;
                        loop {
                            assert!(commands.handle("showUI", &show));
                            let (header, body) = read_instrument_packet(&mut peer).await;
                            if header[4] == 1 { break; }
                            assert_eq!(header[4], 0);
                            let frame = crate::crypto::chacha_open(&key, &crate::crypto::nonce64(nonce), &body, &header).unwrap();
                            assert_eq!(frame[4] & 31, 1);
                            nonce += 1;
                        }
                        assert!(sent.elapsed() >= ID85_MAP_RETURN_DELAY + ID85_RETURN_REPLAY_DELAY);
                        let (header, body) = read_instrument_packet(&mut peer).await;
                        assert_eq!(header[4], 0);
                        let frame = crate::crypto::chacha_open(&key, &crate::crypto::nonce64(nonce), &body, &header).unwrap();
                        assert_eq!(frame[4] & 31, 5);
                        assert_eq!(*frame.last().unwrap(), 0x44, "must sample a new IDR for replay");
                        assert_eq!(read_instrument_packet(&mut peer).await.0[4], 0);
                    }).await.unwrap();
                }
            }
            assert!(commands.handle("stopUI", &command(BMW_IC_UUID, "")));
            assert!(commands.handle("showUI", &show));
            if round == 3 {
                // Leave 250ms on this grant. The on-time allocation must survive
                // a 300ms live encode without resending the preflight frame.
                SLOW_IDR.store(true, Ordering::Release);
                let ingress = commands.ingress.as_ref().unwrap().state.lock();
                let IngressState::Active { request, .. } = &*ingress else { unreachable!() };
                request.send_modify(|r| r.grant_since = Some(Instant::now() - Duration::from_millis(2750)));
            }
            let stop = timeout(limit, read(&mut f.car)).await.unwrap();
            assert!(stop.first_line.starts_with("TEARDOWN "));
            reply(&mut f.car, &stop, 200, &[]).await;
            if matches!(round, 1 | 2) { assert_eq!(timeout(limit, peer.read(&mut [0])).await.unwrap().unwrap(), 0); }
        }
        timeout(limit, workers.pop().unwrap()).await.unwrap().unwrap();
    }

    async fn verify_reselected_map(f: &mut crate::screen_resource::tests::Fixture, uuid: &str, old: i64,
        setup: &crate::rtsp::RtspMessage, commands: &Commands) {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, net::TcpListener, time::timeout};
        assert!(setup.first_line.starts_with("SETUP "));
        let id = instrument_connection(setup);
        assert_ne!(id, old);
        let video = TcpListener::bind("127.0.0.1:0").await.unwrap();
        reply(&mut f.car, setup, 200, &instrument_allocation(uuid, id, &video)).await;
        let (mut peer, _) = timeout(Duration::from_secs(2), video.accept()).await.unwrap().unwrap();
        assert_eq!(read_instrument_packet(&mut peer).await.0[4], 1);
        let (header, body) = read_instrument_packet(&mut peer).await;
        assert_eq!(header[4], 0);
        let key = airplay::stream_key(f.session.shared.as_ref().unwrap(), id as u64);
        let frame = crate::crypto::chacha_open(&key, &crate::crypto::nonce64(0), &body, &header).unwrap();
        assert_eq!(frame[4] & 31, 5);
        assert!(timeout(Duration::from_millis(80), f.car.read_u8()).await.is_err());
        assert!(commands.handle("stopUI", &command(uuid, "")));
        let teardown = read(&mut f.car).await;
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        reply(&mut f.car, &teardown, 200, &[]).await;
    }

    enum ReplyOrder { SetupFirst, AckFirst, ShowAfterAck }

    #[tokio::test]
    async fn setup_before_idless_teardown_ack_releases_once_on_probe_and_selected_streams() {
        for probe in [true, false] {
            exercise_idless_teardown(probe, ReplyOrder::SetupFirst, true).await;
            exercise_idless_teardown(probe, ReplyOrder::SetupFirst, false).await;
        }
    }

    #[tokio::test]
    async fn idless_teardown_ack_before_setup_waits_for_proof_without_blind_retries() {
        for probe in [false, true] {
            exercise_idless_teardown(probe, ReplyOrder::AckFirst, false).await;
            exercise_idless_teardown(probe, ReplyOrder::AckFirst, true).await;
        }
    }

    #[tokio::test]
    async fn show_after_idless_teardown_ack_does_not_rearm_cleanup_before_setup_reply() {
        exercise_idless_teardown(true, ReplyOrder::ShowAfterAck, false).await;
    }

    #[tokio::test]
    async fn missing_setup_after_empty_ack_checks_only_old_id_at_timeout() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, time::timeout};
        let uuid = BMW_IC_UUID;
        let (mut f, info, _main, _peer) = fixture_with_live_main_display(false, uuid, Offer::AwaitingDisplays).await;
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(FixtureMap), ready_map);
        let show = command(uuid, MAP_URL);
        assert!(commands.handle("showUI", &show));
        let setup = read(&mut f.car).await;
        let old = instrument_connection(&setup);
        assert!(commands.handle("stopUI", &command(uuid, "")));
        assert!(commands.handle("showUI", &show));
        let stop = read(&mut f.car).await;
        assert!(stop.first_line.starts_with("TEARDOWN "));
        assert_eq!(instrument_connection(&stop), old);
        let wait = crate::rtsp::RtspChannel::SCREEN_SETUP_TIMEOUT;
        reply(&mut f.car, &stop, 200, &[]).await;
        assert!(timeout(wait - Duration::from_millis(100), f.car.read_u8()).await.is_err());
        let check = read(&mut f.car).await;
        assert!(check.first_line.starts_with("TEARDOWN "));
        assert_eq!(check.body, stop.body);
        let ack = bplist::encode(&Value::dict(vec![("streamConnectionID", Value::int(old))]));
        reply(&mut f.car, &check, 200, &ack).await;
        let next = read(&mut f.car).await;
        let old_video = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        reply(&mut f.car, &setup, 200, &instrument_allocation(uuid, old, &old_video)).await;
        verify_reselected_map(&mut f, uuid, old, &next, &commands).await;
        assert!(timeout(Duration::from_millis(50), old_video.accept()).await.is_err());
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    async fn exercise_idless_teardown(probe: bool, order: ReplyOrder, coalesced: bool) {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::{AsyncReadExt, AsyncWriteExt}, net::TcpListener, time::timeout};
        let ack_first = !matches!(order, ReplyOrder::SetupFirst);
        let show_after_ack = matches!(order, ReplyOrder::ShowAfterAck);
        let uuid = BMW_IC_UUID;
        let (mut f, info, _main, _peer) = fixture_with_live_main_display(probe, uuid, Offer::AwaitingDisplays).await;
        f.session.params.pipeline.lock().control_ready = true;
        let video = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(FixtureMap), ready_map);
        let show = command(uuid, MAP_URL);
        if probe {
            let hint = read(&mut f.car).await;
            assert_eq!(bplist::parse(&hint.body).unwrap().get("type").and_then(Value::as_str), Some("suggestUI"));
            reply(&mut f.car, &hint, 200, &[]).await;
        } else {
            assert!(commands.handle("showUI", &show));
        }
        let setup = read(&mut f.car).await;
        assert!(setup.first_line.starts_with("SETUP "));
        let old = instrument_connection(&setup);
        assert!(commands.handle("stopUI", &command(uuid, "")));
        if !show_after_ack { assert!(commands.handle("showUI", &show)); }
        let stop = read(&mut f.car).await;
        assert!(stop.first_line.starts_with("TEARDOWN "));
        assert_eq!(instrument_connection(&stop), old);
        let wire = |seq: i32, body: &[u8]| {
            let mut bytes = format!("RTSP/1.0 200 OK\r\nCSeq: {seq}\r\nContent-Length: {}\r\n\r\n", body.len()).into_bytes();
            bytes.extend_from_slice(body);
            bytes
        };
        let allocation = wire(setup.cseq().unwrap(), &instrument_allocation(uuid, old, &video));
        let ack = wire(stop.cseq().unwrap(), &[]);
        let pair = if ack_first { [ack, allocation] } else { [allocation, ack] };
        if coalesced {
            f.car.write_all(&pair.concat()).await.unwrap();
        } else {
            f.car.write_all(&pair[0]).await.unwrap();
            if show_after_ack {
                assert!(timeout(Duration::from_millis(50), f.car.read_u8()).await.is_err());
                assert!(commands.handle("showUI", &show));
            }
            let wait = if ack_first { 450 } else { 50 };
            assert!(timeout(Duration::from_millis(wait), f.car.read_u8()).await.is_err(),
                "must wait for the other CSeq before sending another request");
            f.car.write_all(&pair[1]).await.unwrap();
        }
        if ack_first {
            let confirm = timeout(Duration::from_millis(750), read(&mut f.car)).await.unwrap();
            assert!(confirm.first_line.starts_with("TEARDOWN "));
            assert_eq!(confirm.body, stream_body(uuid, None));
            if probe {
                let ingress = commands.ingress.as_ref().unwrap().state.lock();
                let IngressState::Active { request, .. } = &*ingress else { unreachable!() };
                request.send_modify(|r| r.grant_since = Some(Instant::now() - BMW_FIRST_IDR_WINDOW));
            }
            assert!(timeout(Duration::from_millis(50), f.car.read_u8()).await.is_err());
            reply(&mut f.car, &confirm, 200, &[]).await;
        }
        let next = read(&mut f.car).await;
        assert!(next.first_line.starts_with("SETUP "), "duplicate cleanup: {}", next.first_line);
        verify_reselected_map(&mut f, uuid, old, &next, &commands).await;
        assert!(timeout(Duration::from_millis(50), video.accept()).await.is_err());
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[tokio::test]
    async fn stop_during_written_setup_reserves_only_the_old_allocation_across_reselection() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, net::TcpListener, time::timeout};
        enum Order { Confirmed, Unconfirmed, Rejected }
        for (uuid, order) in [(BMW_IC_UUID, Order::Confirmed), (BMW_IC_UUID, Order::Unconfirmed),
            (AUX, Order::Confirmed), (AUX, Order::Rejected)] {
            let (mut f, info, _main, _peer) = fixture_with_live_main_display(false, uuid, Offer::AwaitingDisplays).await;
            let video = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let mut workers = Vec::new();
            let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
                |_| true, |_, _, _| Some(FixtureMap), ready_map);
            let show = command(uuid, MAP_URL);
            assert!(commands.handle("showUI", &show));
            let setup = read(&mut f.car).await;
            let old = instrument_connection(&setup);
            assert!(commands.handle("stopUI", &command(uuid, "")));
            assert!(commands.handle("showUI", &show));
            let stop = timeout(Duration::from_millis(750), read(&mut f.car)).await.expect("waiting for old SETUP");
            assert!(stop.first_line.starts_with("TEARDOWN "));
            assert_eq!(instrument_connection(&stop), old);
            let allocated = instrument_allocation(uuid, old, &video);
            let next = if matches!(order, Order::Rejected) {
                // The car rejects the old allocation while its TEARDOWN is awaiting a reply.
                reply(&mut f.car, &setup, 503, &[]).await;
                let next = timeout(Duration::from_millis(750), read(&mut f.car)).await.unwrap();
                reply(&mut f.car, &stop, 200, &[]).await;
                next
            } else if matches!(order, Order::Confirmed) {
                let ack = bplist::encode(&Value::dict(vec![("streamConnectionID", Value::int(old))]));
                reply(&mut f.car, &stop, 200, &ack).await;
                let next = read(&mut f.car).await;
                reply(&mut f.car, &setup, 200, &allocated).await;
                next
            } else {
                reply(&mut f.car, &stop, 200, &[]).await;
                assert!(timeout(Duration::from_millis(50), f.car.read_u8()).await.is_err());
                reply(&mut f.car, &setup, 200, &allocated).await;
                let retry = read(&mut f.car).await;
                assert!(retry.first_line.starts_with("TEARDOWN "));
                // Simulate the new show having spent its first-IDR window waiting for cleanup.
                {
                    let ingress = commands.ingress.as_ref().unwrap().state.lock();
                    let IngressState::Active { request, .. } = &*ingress else { unreachable!() };
                    request.send_modify(|r| r.grant_since = Some(Instant::now() - BMW_FIRST_IDR_WINDOW));
                }
                reply(&mut f.car, &retry, 200, &[]).await;
                read(&mut f.car).await
            };
            verify_reselected_map(&mut f, uuid, old, &next, &commands).await;
            assert!(timeout(Duration::from_millis(50), video.accept()).await.is_err());
            drop(commands);
            workers.pop().unwrap().await.unwrap();
        }
    }

    fn partial_instrument_socket(session: &mut Arc<ScreenSession>) -> tokio::net::TcpListener {
        use tokio::net::{TcpSocket, TcpStream, UdpSocket};
        struct SmallBuffer;
        impl crate::airplay::SocketProvider for SmallBuffer {
            fn open_tcp(&self, host: &str, port: u16, _: u32) -> Option<TcpStream> {
                let socket = std::net::TcpStream::connect((host, port)).ok()?;
                socket2::SockRef::from(&socket).set_send_buffer_size(4096).unwrap();
                socket.set_nonblocking(true).ok()?;
                TcpStream::from_std(socket).ok()
            }
            fn open_udp(&self, _: &str, _: u16) -> Option<UdpSocket> { None }
        }
        Arc::get_mut(session).unwrap().factory = Arc::new(SmallBuffer);
        let socket = TcpSocket::new_v4().unwrap();
        socket.set_recv_buffer_size(4096).unwrap();
        socket.bind("127.0.0.1:0".parse().unwrap()).unwrap();
        socket.listen(2).unwrap()
    }

    #[tokio::test]
    async fn partial_clear_drains_before_the_new_safe_area_idr_on_the_same_socket() {
        exercise_partial_clear(ClearUpdate::Area).await;
    }

    #[tokio::test]
    async fn partial_clear_coalesces_safe_area_and_keyframe_requests() {
        exercise_partial_clear(ClearUpdate::AreaAndKeyframe).await;
    }

    #[tokio::test]
    async fn partial_clear_is_not_repeated_when_only_a_new_keyframe_is_requested() {
        exercise_partial_clear(ClearUpdate::Keyframe).await;
    }

    enum ClearUpdate { Area, Keyframe, AreaAndKeyframe }

    async fn exercise_partial_clear(update: ClearUpdate) {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, time::timeout};
        const STRIP: [i32; 4] = [28, 0, 8, 48];
        #[derive(Default)]
        struct RecoveringMap { narrow: AtomicBool, cleared: AtomicBool }
        impl MapSource for RecoveringMap {
            fn supports_card_rebind(&self) -> bool { true }
            fn set_presentation(&self, presentation: Presentation) -> bool {
                self.narrow.store(presentation.safe == STRIP, Ordering::Release);
                true
            }
            fn sample(&self, request: Sample) -> Option<Vec<u8>> {
                let marker = match request {
                    Sample::First(_) => 1,
                    Sample::Next(_, _) if !self.cleared.load(Ordering::Acquire) => return None,
                    Sample::Clear(true) if !self.cleared.swap(true, Ordering::AcqRel) => {
                        let mut blank = SAMPLE.to_vec();
                        blank.resize(256 * 1024, 0x55);
                        return Some(blank);
                    }
                    Sample::Clear(_) => 2,
                    Sample::Next(false, _) => 3,
                    Sample::Next(true, _) if self.narrow.load(Ordering::Acquire) => 4,
                    Sample::Next(true, _) => 5,
                };
                Some([SAMPLE, &[marker]].concat())
            }
        }

        let (mut f, info, _main, _peer) = fixture_with_live_main(false).await;
        let video = partial_instrument_socket(&mut f.session);
        let mut panels = f.session.control.cluster_display.get().unwrap().clone();
        let ingress = f.session.control.cluster_ingress();
        panels[0].view_areas = vec![Some(ViewSafeArea { safe: STRIP, background: [0, 0, 64, 48] })];
        ingress.configure_views(&panels);
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(RecoveringMap::default()), ready_map);
        assert!(commands.handle("showUI", &command(AUX, MAP_URL)));
        let setup = read(&mut f.car).await;
        let id = instrument_connection(&setup);
        let key = airplay::stream_key(f.session.shared.as_ref().unwrap(), id as u64);
        reply(&mut f.car, &setup, 200, &instrument_allocation(AUX, id, &video)).await;
        let (mut peer, _) = timeout(Duration::from_secs(2), video.accept()).await.unwrap().unwrap();
        assert_eq!(read_instrument_packet(&mut peer).await.0[4], 1);
        assert_eq!(read_instrument_packet(&mut peer).await.0[4], 0);

        // The header proves the clear is committed. Keep the tail blocked beyond
        // the first-byte budget while the receiver selects the next picture.
        let mut header = [0u8; 128];
        timeout(Duration::from_secs(6), peer.read_exact(&mut header)).await.unwrap().unwrap();
        let size = u32::from_le_bytes(header[..4].try_into().unwrap()) as usize;
        assert!(size > 200_000 && header[4] == 0);
        let change_area = matches!(update, ClearUpdate::Area | ClearUpdate::AreaAndKeyframe);
        if change_area {
            let update = Value::dict(vec![("uuid", Value::str(AUX)), ("viewAreaIndex", Value::int(0))]);
            assert_eq!(ingress.update_area(&update, Instant::now()), Some(true));
        }
        if matches!(update, ClearUpdate::Keyframe | ClearUpdate::AreaAndKeyframe) {
            assert!(commands.handle("forceKeyFrame", &command(AUX, "")));
        }
        assert!(timeout(Duration::from_millis(550), f.car.read_u8()).await.is_err());
        let mut tail = vec![0; size];
        timeout(Duration::from_secs(2), peer.read_exact(&mut tail)).await.unwrap().unwrap();
        let clear = crate::crypto::chacha_open(&key, &crate::crypto::nonce64(1), &tail, &header).unwrap();
        assert_eq!(clear.last(), Some(&0x55));
        let (header, body) = read_instrument_packet(&mut peer).await;
        let live = crate::crypto::chacha_open(&key, &crate::crypto::nonce64(2), &body, &header).unwrap();
        assert_eq!(live[4] & 31, 5);
        assert_eq!(live.last().copied(), Some(if change_area { 4 } else { 5 }), "expected one fresh IDR, no second clear");
        assert!(commands.handle("stopUI", &command(AUX, "")));
        let teardown = read(&mut f.car).await;
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        assert_eq!(teardown.body, stream_body(AUX, None));
        reply(&mut f.car, &teardown, 200, &[]).await;
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[tokio::test]
    async fn stop_during_partial_instrument_write_allows_immediate_reselection() {
        exercise_partial_instrument_write(true).await;
        exercise_partial_instrument_write(false).await;
    }

    async fn exercise_partial_instrument_write(drain: bool) {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, time::timeout};
        struct LargeMap;
        impl MapSource for LargeMap {
            fn sample(&self, _: Sample) -> Option<Vec<u8>> {
                let mut frame = SAMPLE.to_vec();
                frame.resize(256 * 1024, 0x55);
                Some(frame)
            }
        }
        let (mut f, info, _main, _peer) = fixture_with_live_main_display(false, BMW_IC_UUID, Offer::AwaitingDisplays).await;
        let video = partial_instrument_socket(&mut f.session);
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(LargeMap), ready_map);
        let show = command(BMW_IC_UUID, MAP_URL);
        assert!(commands.handle("showUI", &show));
        let setup = read(&mut f.car).await;
        let old = instrument_connection(&setup);
        reply(&mut f.car, &setup, 200, &instrument_allocation(BMW_IC_UUID, old, &video)).await;
        let (mut peer, _) = timeout(Duration::from_secs(2), video.accept()).await.unwrap().unwrap();
        assert_eq!(read_instrument_packet(&mut peer).await.0[4], 1);
        let mut header = [0; 128];
        timeout(Duration::from_secs(2), peer.read_exact(&mut header)).await.unwrap().unwrap();
        assert_eq!(header[4], 0);
        assert!(commands.handle("stopUI", &command(BMW_IC_UUID, "")));
        assert!(commands.handle("showUI", &show));
        let mut tail = Vec::new();
        let size = u32::from_le_bytes(header[..4].try_into().unwrap()) as usize;
        if drain {
            tail.resize(size, 0);
            timeout(Duration::from_secs(1), peer.read_exact(&mut tail)).await.unwrap().unwrap();
            let key = airplay::stream_key(f.session.shared.as_ref().unwrap(), old as u64);
            assert!(crate::crypto::chacha_open(&key, &crate::crypto::nonce64(0), &tail, &header).is_ok());
        }
        let stop = timeout(Duration::from_millis(750), read(&mut f.car)).await.expect("blocked video delayed stopUI");
        assert!(stop.first_line.starts_with("TEARDOWN "));
        assert!(timeout(Duration::from_millis(50), f.car.read_u8()).await.is_err());
        reply(&mut f.car, &stop, 200, &[]).await;
        let next = read(&mut f.car).await;
        verify_reselected_map(&mut f, BMW_IC_UUID, old, &next, &commands).await;
        timeout(Duration::from_secs(2), peer.read_to_end(&mut tail)).await.unwrap().unwrap();
        if drain { assert_eq!(tail.len(), size); } else { assert!(tail.len() < size); }
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[tokio::test]
    async fn a_new_grant_cannot_setup_until_the_old_teardown_is_confirmed() {
        use crate::screen_resource::tests::{read, reply};
        let (mut f, info, _main, _peer) = fixture_with_live_main(false).await;
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(FixtureMap), ready_map);
        assert!(commands.handle("showUI", &command(AUX, BMW_MAP_URL)));
        let first = read(&mut f.car).await;
        assert!(first.first_line.starts_with("SETUP "));
        assert!(commands.handle("stopUI", &command(AUX, "")));
        let allocated = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("uuid", Value::str(AUX)), ("dataPort", Value::int(4400)),
        ])]))]));
        reply(&mut f.car, &first, 200, &allocated).await;
        let teardown = read(&mut f.car).await;
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        assert!(commands.handle("showUI", &command(AUX, BMW_MAP_URL)));
        let rejected = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("uuid", Value::str(AUX)), ("status", Value::int(17)),
        ])]))]));
        reply(&mut f.car, &teardown, 200, &rejected).await;
        let retry = read(&mut f.car).await;
        assert!(retry.first_line.starts_with("TEARDOWN "));
        let body = bplist::parse(&retry.body).unwrap();
        assert_eq!(setup_stream::select(&body, 111, false).unwrap().get("uuid"), Some(&Value::str(AUX)));
        reply(&mut f.car, &retry, 200, &rejected).await;
        let retry = read(&mut f.car).await;
        assert!(retry.first_line.starts_with("TEARDOWN "));
        reply(&mut f.car, &retry, 200, &[]).await;
        let next = read(&mut f.car).await;
        assert!(next.first_line.starts_with("SETUP "));
        reply(&mut f.car, &next, 400, &[]).await;
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[test]
    fn early_selection_is_replayed_only_for_the_negotiated_uuid_and_session() {
        let since = Instant::now();
        let old = since - Duration::from_secs(1);
        let show = command(AUX, MAP_URL);
        let stop = command(AUX, "");
        let ingress = Ingress::default();
        ingress.queue("showUI", &show, old, || true);
        assert!(ingress.attach(AUX.into(), since, Request::default()).borrow().grant.is_none());

        let ingress = Ingress::default();
        ingress.queue("showUI", &show, since + Duration::from_millis(2), || true);
        ingress.queue("stopUI", &stop, since + Duration::from_millis(1), || true);
        ingress.queue("stopUI", &command(MAIN, ""), since + Duration::from_millis(3), || true);
        let rx = ingress.attach(AUX.into(), since, Request::default());
        assert!(rx.borrow().grant.is_some());
        // For a clock tie across the two readers, the explicit withdrawal wins.
        ingress.queue("stopUI", &stop, since + Duration::from_millis(2), || true);
        ingress.queue("showUI", &show, since + Duration::from_millis(2), || true);
        assert!(rx.borrow().grant.is_none());
    }

    #[tokio::test]
    async fn either_rtsp_reader_revokes_queued_setup_before_dispatch() {
        use crate::screen_resource::tests::read;
        use tokio::{io::{AsyncReadExt, AsyncWriteExt}, net::{TcpListener, TcpStream}, time::timeout};
        for event_path in [true, false] {
            let (mut f, info, _main, _peer) = fixture_with_live_main(false).await;
            let channel = f.session.control.clone();
            let writer = channel.hold_writer_for_test().await;
            let before = channel.last_cseq_for_test();
            let mut workers = Vec::new();
            let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
                |_| true, |_, _, _| Some(FixtureMap), ready_map);
            let mut rx = match &*commands.ingress.as_ref().unwrap().state.lock() {
                IngressState::Active { request, .. } => request.subscribe(),
                _ => unreachable!(),
            };
            assert!(commands.handle("showUI", &command(AUX, BMW_MAP_URL)));
            timeout(Duration::from_secs(2), async {
                while channel.last_cseq_for_test() == before { tokio::task::yield_now().await; }
            }).await.unwrap();
            let event = if event_path {
                let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
                let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
                let (peer, _) = listener.accept().await.unwrap();
                let (r, w) = socket.into_split();
                let (event, inbound) = channel.spawn_event(r, w, None, Arc::new(|_, _| {}));
                Some((event, inbound, peer))
            } else { None };
            let mut event = event;
            let wire = event.as_mut().map_or(&mut f.car, |(_, _, peer)| peer);
            wire.write_all(&stop_request()).await.unwrap();
            timeout(Duration::from_secs(2), rx.wait_for(|request| request.grant.is_none())).await.unwrap().unwrap();
            drop(writer);
            let ack = read(wire).await;
            assert_eq!(ack.status(), 200);
            if let Some((_, inbound, _)) = &event { assert_eq!(inbound.len(), 1); }
            let mut byte = [0];
            assert!(timeout(Duration::from_millis(150), f.car.read(&mut byte)).await.is_err());
            drop(commands);
            workers.pop().unwrap().await.unwrap();
        }
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 3)]
    async fn event_stop_can_register_while_the_setup_first_byte_waits_for_main_ownership() {
        exercise_stop_during_main_contention(true).await;
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 4)]
    async fn control_stop_releases_the_queued_setup_writer_before_main_ownership_returns() {
        exercise_stop_during_main_contention(false).await;
    }

    async fn exercise_stop_during_main_contention(event_path: bool) {
        use crate::screen_resource::tests::read;
        use tokio::{io::AsyncReadExt, net::{TcpListener, TcpStream}, time::timeout};
        let (mut f, info, _main, _peer) = fixture_with_live_main(false).await;
        let channel = f.session.control.clone();
        let mut event = if event_path {
            let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            let (peer, _) = listener.accept().await.unwrap();
            let (r, w) = socket.into_split();
            let (event, inbound) = channel.spawn_event(r, w, None, Arc::new(|_, _| {}));
            Some((event, inbound, peer))
        } else { None };
        let wire = event.as_mut().map_or(&mut f.car, |(_, _, peer)| peer);
        wire.writable().await.unwrap();
        let writer = channel.hold_writer_for_test().await;
        let before = channel.last_cseq_for_test();
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(FixtureMap), ready_map);
        assert!(commands.handle("showUI", &command(AUX, BMW_MAP_URL)));
        let grant = match &*commands.ingress.as_ref().unwrap().state.lock() {
            IngressState::Active { request, .. } => request.borrow().grant.clone().unwrap(),
            _ => unreachable!(),
        };
        timeout(Duration::from_secs(2), async {
            while channel.last_cseq_for_test() == before { tokio::task::yield_now().await; }
        }).await.unwrap();
        {
            let _main = f.session.params.pipeline.lock();
            drop(writer);
            let deadline = Instant::now() + Duration::from_secs(1);
            while !channel.has_pending_reply_for_test(before + 1) && Instant::now() < deadline {
                std::thread::sleep(Duration::from_millis(1));
            }
            assert!(channel.has_pending_reply_for_test(before + 1));
            // Exercise both an immediate stop and contention spanning multiple
            // 16 ms video-pump ticks. The pending CSeq is the synchronization point.
            if !event_path { std::thread::sleep(Duration::from_millis(45)); }
            let stop = stop_request();
            assert_eq!(wire.try_write(&stop).unwrap(), stop.len());
            // The reader must revoke the grant and the unsent SETUP must release the
            // control writer even while the main lock is held. Use an independent clock.
            let deadline = Instant::now() + Duration::from_secs(1);
            while channel.has_pending_reply_for_test(before + 1) && Instant::now() < deadline {
                std::thread::sleep(Duration::from_millis(1));
            }
            assert!(!grant.load(Ordering::Acquire), "stopUI did not revoke the grant");
            assert!(!channel.has_pending_reply_for_test(before + 1), "withdrawn SETUP retained the writer");
        }
        let ack = read(wire).await;
        assert_eq!((ack.status(), ack.cseq()), (200, Some(5)));
        if let Some((_, inbound, _)) = &mut event {
            let stop = timeout(Duration::from_secs(1), inbound.recv()).await.unwrap().unwrap();
            assert_eq!(stop.cseq(), Some(5));
        }
        let mut byte = [0];
        assert!(timeout(Duration::from_millis(150), f.car.read(&mut byte)).await.is_err());
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[tokio::test]
    async fn a_blocked_ack_does_not_delay_instrument_registration_until_a_later_show() {
        use crate::screen_resource::tests::read;
        use tokio::{io::AsyncWriteExt, net::{TcpListener, TcpStream}, time::timeout};
        let (mut f, info, _main, _peer) = fixture_with_live_main(false).await;
        let channel = f.session.control.clone();
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut event_peer, _) = listener.accept().await.unwrap();
        let (r, w) = socket.into_split();
        let (event, mut inbound) = channel.spawn_event(r, w, None, Arc::new(|_, _| {}));
        let writer = event.hold_writer_for_test().await;
        let mut workers = Vec::new();
        let commands = Commands::with_source::<FixtureMap>(&info, &accepted_alt_screen(), f.session.clone(),
            &mut workers, |_| true, |_, _, _| None, ready_map);
        let mut observed = match &*commands.ingress.as_ref().unwrap().state.lock() {
            IngressState::Active { request, .. } => request.subscribe(),
            _ => unreachable!(),
        };
        let ping = bplist::encode(&Value::dict(vec![("type", Value::str("ping"))]));
        event_peer.write_all(format!("POST /command RTSP/1.0\r\nCSeq: 4\r\nContent-Length: {}\r\n\r\n", ping.len()).as_bytes()).await.unwrap();
        event_peer.write_all(&ping).await.unwrap();
        assert_eq!(timeout(Duration::from_secs(2), inbound.recv()).await.unwrap().unwrap().cseq(), Some(4));
        event_peer.write_all(&stop_request()).await.unwrap();
        timeout(Duration::from_secs(2), observed.wait_for(|request| request.selection == 1)).await.unwrap().unwrap();

        let mut show = command(AUX, BMW_MAP_URL);
        let Value::Dict(fields) = &mut show else { unreachable!() };
        fields.push((Value::str("type"), Value::str("showUI")));
        let body = bplist::encode(&show);
        f.car.write_all(format!("POST /command RTSP/1.0\r\nCSeq: 6\r\nContent-Length: {}\r\n\r\n", body.len()).as_bytes()).await.unwrap();
        f.car.write_all(&body).await.unwrap();
        assert_eq!(read(&mut f.car).await.status(), 200);
        drop(writer);
        assert!(observed.borrow().has_live_grant());
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[test]
    fn a_route_wakeup_is_consumed_before_it_becomes_unready() {
        let mut cleanup = Cleanup::new(RetiredStream { connection: 123, late_setup: None, unconfirmed_setup: false,
            recover_after_timeout: false, sender_until_teardown: None }, 0, Some(0), 0, 1);
        for _ in 0..4 { cleanup.failed(0, "receiver rejected"); }
        assert!(cleanup.deadline(0, Some(1), 1).is_some());
        for _ in 0..3 {
            assert!(cleanup.deadline(0, None, 0).is_some());
            cleanup.failed(0, "receiver rejected");
        }
        assert!(cleanup.deadline(0, Some(1), 1).is_none());
        assert!(cleanup.deadline(0, Some(2), 1).is_some());
    }

    #[tokio::test]
    async fn a_navigation_change_withdraws_setup_waiting_for_the_first_byte() {
        use std::sync::atomic::AtomicU64;
        use tokio::{io::AsyncReadExt, time::timeout};
        static ROUND: AtomicU64 = AtomicU64::new(0);
        let (mut f, info, _main, _peer) = fixture_with_live_main(true).await;
        let channel = f.session.control.clone();
        let writer = channel.hold_writer_for_test().await;
        let before = channel.last_cseq_for_test();
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(FixtureMap), || MapStatus { round: ROUND.load(Ordering::Acquire), ..ready_map() });
        assert!(commands.handle("showUI", &command(AUX, BMW_MAP_URL)));
        timeout(Duration::from_secs(2), async {
            while channel.last_cseq_for_test() == before { tokio::task::yield_now().await; }
        }).await.unwrap();
        ROUND.store(1, Ordering::Release);
        drop(writer);
        let mut byte = [0];
        assert!(timeout(Duration::from_millis(200), f.car.read(&mut byte)).await.is_err());
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[tokio::test]
    async fn late_setup_failure_does_not_revoke_the_new_rounds_map_selection() {
        use crate::screen_resource::tests::{read, reply};
        use std::sync::atomic::AtomicU64;
        static ROUND: AtomicU64 = AtomicU64::new(0);
        let (mut f, info, _main, _peer) = fixture_with_live_main(false).await;
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(FixtureMap), || MapStatus { round: ROUND.load(Ordering::Acquire), ..ready_map() });
        assert!(commands.handle("showUI", &command(AUX, BMW_MAP_URL)));
        let old = read(&mut f.car).await;
        assert!(old.first_line.starts_with("SETUP "));
        ROUND.store(1, Ordering::Release);
        reply(&mut f.car, &old, 400, &[]).await;
        let next = read(&mut f.car).await;
        assert!(next.first_line.starts_with("SETUP "));
        assert_ne!(old.cseq(), next.cseq());
        reply(&mut f.car, &next, 400, &[]).await;
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[tokio::test]
    async fn late_setup_failure_cannot_revoke_selection_on_a_replacement_main_connection() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::time::timeout;
        let (mut f, info, _main, _peer) = fixture_with_live_main(false).await;
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(FixtureMap), ready_map);
        assert!(commands.handle("showUI", &command(AUX, BMW_MAP_URL)));
        let old = read(&mut f.car).await;
        assert!(old.first_line.starts_with("SETUP "));
        {
            let mut pipeline = f.session.params.pipeline.lock();
            let mut replacement = pipeline.main_video_connection.clone().unwrap();
            replacement.id += 1;
            pipeline.main_video_connection = Some(replacement);
        }
        reply(&mut f.car, &old, 400, &[]).await;
        let next = timeout(Duration::from_secs(2), read(&mut f.car)).await.expect("replacement SETUP");
        assert!(next.first_line.starts_with("SETUP "));
        assert_ne!(old.cseq(), next.cseq());
        reply(&mut f.car, &next, 400, &[]).await;
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[tokio::test]
    async fn a_stop_during_old_cleanup_does_not_suppress_the_new_rounds_suggestion() {
        use crate::screen_resource::tests::{read, reply};
        use std::sync::atomic::AtomicU64;
        static ROUND: AtomicU64 = AtomicU64::new(0);
        let (mut f, info, _main, _peer) = fixture_with_live_main(true).await;
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(FixtureMap), || MapStatus { round: ROUND.load(Ordering::Acquire), ..ready_map() });
        assert!(commands.handle("showUI", &command(AUX, BMW_MAP_URL)));
        let setup = read(&mut f.car).await;
        assert!(setup.first_line.starts_with("SETUP "));
        ROUND.store(1, Ordering::Release);
        let allocated = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("uuid", Value::str(AUX)), ("dataPort", Value::int(4400)),
        ])]))]));
        reply(&mut f.car, &setup, 200, &allocated).await;
        let teardown = read(&mut f.car).await;
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        assert!(commands.handle("stopUI", &command(AUX, "")));
        reply(&mut f.car, &teardown, 200, &[]).await;
        let hint = read(&mut f.car).await;
        assert_eq!(bplist::parse(&hint.body).unwrap().get("type").and_then(Value::as_str), Some("suggestUI"));
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[tokio::test]
    async fn a_stop_of_a_new_show_during_old_cleanup_suppresses_only_that_round() {
        use crate::screen_resource::tests::{read, reply};
        use std::sync::atomic::AtomicU64;
        use tokio::{io::AsyncReadExt, time::timeout};
        static ROUND: AtomicU64 = AtomicU64::new(0);
        let (mut f, info, _main, _peer) = fixture_with_live_main(true).await;
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(FixtureMap), || MapStatus { round: ROUND.load(Ordering::Acquire), ..ready_map() });
        assert!(commands.handle("showUI", &command(AUX, BMW_MAP_URL)));
        let setup = read(&mut f.car).await;
        assert!(setup.first_line.starts_with("SETUP "));
        ROUND.store(1, Ordering::Release);
        let allocated = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("uuid", Value::str(AUX)), ("dataPort", Value::int(4400)),
        ])]))]));
        reply(&mut f.car, &setup, 200, &allocated).await;
        let teardown = read(&mut f.car).await;
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        assert!(commands.handle("stopUI", &command(AUX, "")));
        assert!(commands.handle("showUI", &command(AUX, MAP_URL)));
        assert!(commands.handle("stopUI", &command(AUX, "")));
        reply(&mut f.car, &teardown, 200, &[]).await;
        let mut byte = [0];
        assert!(timeout(Duration::from_millis(150), f.car.read(&mut byte)).await.is_err());
        ROUND.store(2, Ordering::Release);
        let hint = timeout(Duration::from_secs(2), read(&mut f.car)).await.expect("next route suggestion");
        assert_eq!(bplist::parse(&hint.body).unwrap().get("type").and_then(Value::as_str), Some("suggestUI"));
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[test]
    fn stopping_an_observed_show_does_not_suppress_a_route_that_already_followed_it() {
        let mut suggestion = SuggestionState::default();
        let mut request = Request::default();
        let now = Instant::now();
        assert!(Selection { received_at: now, map_options: Some(0), stop_ui: false }.apply_to_display(0, &mut request));
        suggestion.observe(&request, ready_map(), None);
        let cleanup = Cleanup::new(RetiredStream { connection: 123, late_setup: None, unconfirmed_setup: false,
            recover_after_timeout: false, sender_until_teardown: None }, 0, Some(0), request.show_revision, 1);
        assert!(Selection { received_at: now + Duration::from_millis(1), map_options: Some(1), stop_ui: false }.apply_to_display(1, &mut request));
        assert!(suggestion.needs_update(&request));
        suggestion.observe(&request, MapStatus { round: 1, ..ready_map() }, Some(&cleanup));
        assert!(Selection { received_at: now + Duration::from_millis(2), map_options: None, stop_ui: true }.apply(&mut request));
        suggestion.observe(&request, MapStatus { round: 2, ..ready_map() }, Some(&cleanup));
        assert_eq!(suggestion.suggested_round, Some(1));
    }

    #[tokio::test]
    async fn served_probe_cleanup_cannot_rearm_an_already_written_grant() {
        let (f, _, _main, _peer) = fixture_with_live_main_display(false, BMW_IC_UUID, Offer::BmwInstrument).await;
        let main = current_main_connection(&f.session).unwrap();
        let origin = ProbeOrigin { main, display_index: 0, selection: 0, show_revision: 0 };
        let mut request = Request::default();
        let show = Selection { received_at: Instant::now(), map_options: Some(0), stop_ui: false };
        assert!(show.apply_to_display(0, &mut request));
        assert!(origin.first_frame_window(&f.session, &request).is_some());
        request.first_idr_written.store(true, Ordering::Release);
        let retired = ProbeRetirement {
            stream: RetiredStream { connection: 36, late_setup: None, unconfirmed_setup: false, recover_after_timeout: false, sender_until_teardown: None },
            wrote_idr: true, served_show: Some(request.show_revision),
        };
        let cleanup = Cleanup::from_probe(origin, 0, 1, retired);
        assert_eq!(cleanup.retired_show_revision, request.show_revision);
        assert!(cleanup.probe_origin.is_none());
        assert!(origin.first_frame_window(&f.session, &request).is_none());
        let stop = Selection { received_at: show.received_at + Duration::from_millis(1), map_options: None, stop_ui: true };
        assert!(stop.apply_to_display(0, &mut request));
        assert!(cleanup.reselected_window(&f.session, &request).is_none());
        let again = Selection { received_at: stop.received_at + Duration::from_millis(1), ..show };
        assert!(again.apply_to_display(0, &mut request));
        assert_eq!(cleanup.reselected_window(&f.session, &request).unwrap().0, (main, request.show_revision, 0));
        request.first_idr_written.store(true, Ordering::Release);
        assert!(cleanup.reselected_window(&f.session, &request).is_none());
    }

    #[tokio::test]
    async fn retired_stream_retries_without_show_and_keeps_a_new_show_during_the_final_retry() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, time::timeout};
        let (mut f, info, _main, _peer) = fixture_with_live_main(false).await;
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(FixtureMap), ready_map);
        assert!(commands.handle("showUI", &command(AUX, BMW_MAP_URL)));
        let first = read(&mut f.car).await;
        assert!(first.first_line.starts_with("SETUP "));
        assert!(commands.handle("stopUI", &command(AUX, "")));
        let allocated = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("uuid", Value::str(AUX)), ("dataPort", Value::int(4400)),
        ])]))]));
        reply(&mut f.car, &first, 200, &allocated).await;
        let rejected = bplist::encode(&Value::dict(vec![("status", Value::int(17))]));
        for attempt in 0..=3 {
            let teardown = read(&mut f.car).await;
            assert!(teardown.first_line.starts_with("TEARDOWN "));
            if attempt == 3 { assert!(commands.handle("showUI", &command(AUX, BMW_MAP_URL))); }
            reply(&mut f.car, &teardown, 200, &rejected).await;
        }
        for _ in 0..3 {
            let teardown = read(&mut f.car).await;
            assert!(teardown.first_line.starts_with("TEARDOWN "));
            reply(&mut f.car, &teardown, 200, &rejected).await;
        }
        let mut byte = [0];
        assert!(timeout(Duration::from_millis(1_250), f.car.read(&mut byte)).await.is_err());
        let ingress = commands.ingress.as_ref().unwrap();
        if let IngressState::Active { request, .. } = &*ingress.state.lock() {
            assert!(request.borrow().grant.as_ref().unwrap().load(Ordering::Acquire));
        } else { unreachable!(); }
        assert!(commands.handle("showUI", &command(AUX, BMW_MAP_URL)));
        assert!(timeout(Duration::from_millis(1_250), f.car.read(&mut byte)).await.is_err());
        assert!(commands.handle("stopUI", &command(AUX, "")));
        assert!(commands.handle("showUI", &command(AUX, BMW_MAP_URL)));
        let teardown = read(&mut f.car).await;
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        reply(&mut f.car, &teardown, 200, &[]).await;
        let next = read(&mut f.car).await;
        assert!(next.first_line.starts_with("SETUP "));
        reply(&mut f.car, &next, 400, &[]).await;
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[tokio::test]
    async fn a_new_route_rearms_parked_cleanup_before_making_a_suggestion() {
        use crate::screen_resource::tests::{read, reply};
        use std::sync::atomic::AtomicU64;
        use tokio::{io::AsyncReadExt, time::timeout};
        static ROUTE: AtomicU64 = AtomicU64::new(0);
        let (mut f, info, _main, _peer) = fixture_with_live_main(true).await;
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(FixtureMap), || {
                let round = ROUTE.load(Ordering::Acquire);
                MapStatus { round, ..ready_map() }
            });
        assert!(commands.handle("showUI", &command(AUX, BMW_MAP_URL)));
        let first = read(&mut f.car).await;
        assert!(first.first_line.starts_with("SETUP "));
        assert!(commands.handle("stopUI", &command(AUX, "")));
        let allocated = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("uuid", Value::str(AUX)), ("dataPort", Value::int(4400)),
        ])]))]));
        reply(&mut f.car, &first, 200, &allocated).await;
        let rejected = bplist::encode(&Value::dict(vec![("status", Value::int(17))]));
        for _ in 0..4 {
            let teardown = read(&mut f.car).await;
            assert!(teardown.first_line.starts_with("TEARDOWN "));
            reply(&mut f.car, &teardown, 200, &rejected).await;
        }
        let mut byte = [0];
        assert!(timeout(Duration::from_millis(300), f.car.read(&mut byte)).await.is_err());
        ROUTE.store(1, Ordering::Release);
        for _ in 0..3 {
            let retry = read(&mut f.car).await;
            assert!(retry.first_line.starts_with("TEARDOWN "));
            reply(&mut f.car, &retry, 200, &rejected).await;
        }
        assert!(timeout(Duration::from_millis(1_200), f.car.read(&mut byte)).await.is_err());
        ROUTE.store(2, Ordering::Release);
        let retry = read(&mut f.car).await;
        assert!(retry.first_line.starts_with("TEARDOWN "));
        assert!(timeout(Duration::from_millis(150), f.car.read(&mut byte)).await.is_err());
        reply(&mut f.car, &retry, 200, &[]).await;
        let suggestion = read(&mut f.car).await;
        assert_eq!(bplist::parse(&suggestion.body).unwrap().get("type").and_then(Value::as_str), Some("suggestUI"));
        assert!(commands.handle("showUI", &command(AUX, BMW_MAP_URL)));
        let setup = read(&mut f.car).await;
        assert!(setup.first_line.starts_with("SETUP "));
        reply(&mut f.car, &setup, 400, &[]).await;
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[tokio::test]
    async fn a_failed_stream_preserves_show_ui_for_the_next_route_after_cleanup() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, time::timeout};
        static NEXT_ROUTE: AtomicBool = AtomicBool::new(false);
        let (mut f, info, _main, _peer) = fixture_with_live_main(true).await;
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(FixtureMap), || MapStatus {
                round: NEXT_ROUTE.load(Ordering::Acquire) as u64, ..ready_map()
            });
        let initial = read(&mut f.car).await;
        assert!(initial.first_line.starts_with("POST /command "));
        assert!(commands.handle("showUI", &command(AUX, BMW_MAP_URL)));
        let setup = read(&mut f.car).await;
        assert!(setup.first_line.starts_with("SETUP "));
        // An accepted SETUP with no usable video port still leaves an allocation to retire.
        let invalid = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("uuid", Value::str(AUX)), ("dataPort", Value::int(0)),
        ])]))]));
        reply(&mut f.car, &setup, 200, &invalid).await;
        let teardown = read(&mut f.car).await;
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        reply(&mut f.car, &teardown, 200, &[]).await;
        let mut byte = [0];
        assert!(timeout(Duration::from_millis(150), f.car.read(&mut byte)).await.is_err());
        NEXT_ROUTE.store(true, Ordering::Release);
        let next = read(&mut f.car).await;
        assert!(next.first_line.starts_with("SETUP "));
        reply(&mut f.car, &next, 400, &[]).await;
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[tokio::test]
    async fn suggestion_can_retry_after_the_writer_times_out_before_the_first_byte() {
        use crate::screen_resource::tests::read;
        use tokio::{io::AsyncReadExt, time::timeout};
        let (mut f, info, _main, _peer) = fixture_with_live_main(true).await;
        let channel = f.session.control.clone();
        let writer = channel.hold_writer_for_test().await;
        let before = channel.last_cseq_for_test();
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(FixtureMap), ready_map);
        timeout(Duration::from_secs(2), async {
            while channel.last_cseq_for_test() == before { tokio::task::yield_now().await; }
        }).await.unwrap();
        tokio::time::sleep(Duration::from_millis(3_200)).await;
        drop(writer);
        let suggestion = read(&mut f.car).await;
        assert_eq!(suggestion.cseq(), Some(before + 2));
        assert_eq!(bplist::parse(&suggestion.body).unwrap().get("type").and_then(Value::as_str), Some("suggestUI"));
        let mut byte = [0];
        assert!(timeout(Duration::from_millis(1_200), f.car.read(&mut byte)).await.is_err());
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[tokio::test]
    async fn a_missing_map_sample_does_not_reissue_a_suggestion() {
        use crate::screen_resource::tests::read;
        use std::sync::atomic::AtomicU64;
        use tokio::{io::AsyncReadExt, time::timeout};
        static ACTIVE: AtomicBool = AtomicBool::new(true);
        static READY: AtomicBool = AtomicBool::new(true);
        static ROUND: AtomicU64 = AtomicU64::new(0);
        let (mut f, info, _main, _peer) = fixture_with_live_main(true).await;
        let mut workers = Vec::new();
        let commands = Commands::with_source(&info, &accepted_alt_screen(), f.session.clone(), &mut workers,
            |_| true, |_, _, _| Some(FixtureMap), || MapStatus {
                round: ROUND.load(Ordering::Acquire), active: ACTIVE.load(Ordering::Acquire), ready: READY.load(Ordering::Acquire), ..ready_map()
            });
        let first = read(&mut f.car).await;
        assert!(first.first_line.starts_with("POST /command "));
        READY.store(false, Ordering::Release);
        tokio::time::sleep(Duration::from_millis(1_200)).await;
        READY.store(true, Ordering::Release);
        let mut byte = [0];
        assert!(timeout(Duration::from_millis(1_100), f.car.read(&mut byte)).await.is_err());
        READY.store(false, Ordering::Release);
        ACTIVE.store(false, Ordering::Release);
        ROUND.store(1, Ordering::Release);
        assert!(commands.handle("stopUI", &command(AUX, "")));
        assert!(timeout(Duration::from_millis(150), f.car.read(&mut byte)).await.is_err());
        ACTIVE.store(true, Ordering::Release);
        READY.store(true, Ordering::Release);
        let next = read(&mut f.car).await;
        assert!(next.first_line.starts_with("POST /command "));
        assert_ne!(first.cseq(), next.cseq());
        drop(commands);
        workers.pop().unwrap().await.unwrap();
    }

    #[test]
    fn top_level_map_url_and_nested_display_uuid_use_the_existing_grant() {
        let (commands, rx) = test_commands(Instant::now());
        assert!(commands.handle("showUI", &command(AUX, BMW_MAP_URL)));
        let grant = rx.borrow().grant.clone().unwrap();
        let mixed = Value::dict(vec![
            ("params", Value::dict(vec![("uuid", Value::str(&AUX.to_uppercase()))])),
            ("url", Value::str(BMW_MAP_URL)),
        ]);
        assert!(commands.handle("showUI", &mixed));
        assert!(grant.load(Ordering::Acquire));
        assert!(Arc::ptr_eq(&grant, rx.borrow().grant.as_ref().unwrap()));
    }

    #[test]
    fn a_show_with_only_the_instrument_uuid_revokes_the_map() {
        let (commands, rx) = test_commands(Instant::now());
        assert!(commands.handle("showUI", &command(AUX, BMW_MAP_URL)));
        let grant = rx.borrow().grant.clone().unwrap();
        let malformed = Value::dict(vec![("uuid", Value::str(AUX)), ("url", Value::int(42))]);
        assert!(commands.handle("showUI", &malformed));
        assert!(grant.load(Ordering::Acquire));
        let conflicting = Value::dict(vec![
            ("url", Value::str("non-map")),
            ("params", Value::dict(vec![("uuid", Value::str(AUX)), ("url", Value::str(BMW_MAP_URL))])),
        ]);
        assert!(commands.handle("showUI", &conflicting));
        assert!(grant.load(Ordering::Acquire));
        let uuid_only = Value::dict(vec![("params", Value::dict(vec![("uuid", Value::str(AUX))]))]);
        assert!(commands.handle("showUI", &uuid_only));
        assert!(!grant.load(Ordering::Acquire));
        assert!(!rx.borrow().has_live_grant());
    }

    #[test]
    fn ambiguous_initial_url_does_not_grant_the_map() {
        let mut instrument = display(111, AUX);
        let Value::Dict(fields) = &mut instrument else { unreachable!() };
        fields.push((Value::str("initialURL"), Value::str(MAP_URL)));
        fields.push((Value::str("initialURL"), Value::str("")));
        assert!(declared(vec![display(110, MAIN), instrument]).unwrap().initial_map.is_none());
    }
    #[tokio::test]
    async fn requested_cluster_setup_waits_for_a_frame_on_the_current_main_connection() {
        use crate::screen_resource::tests::{Fixture, read, reply};
        use tokio::{net::{TcpListener, TcpStream}, time::timeout};
        // stopUI may outrun dispatch of the 400 reply. Only a cleanup for that
        // exact previous SETUP is allowed before the new main sender writes.
        async fn expect_no_setup(car: &mut TcpStream, previous: &crate::rtsp::RtspMessage) {
            if timeout(Duration::from_millis(50), car.peek(&mut [0])).await.is_err() { return; }
            let cleanup = read(car).await;
            assert!(cleanup.first_line.starts_with("TEARDOWN "), "{}", cleanup.first_line);
            let id = |msg: &crate::rtsp::RtspMessage| {
                let body = bplist::parse(&msg.body).unwrap();
                let stream = setup_stream::select(&body, 111, false).unwrap();
                assert_eq!(stream.get("uuid").and_then(Value::as_str), Some(AUX));
                stream.get("streamConnectionID").and_then(Value::as_int).unwrap()
            };
            assert_eq!(id(&cleanup), id(previous));
            reply(car, &cleanup, 200, &[]).await;
            assert!(timeout(Duration::from_millis(50), car.peek(&mut [0])).await.is_err());
        }
        let mut f = Fixture::new(crate::modes::Modes::initial()).await;
        let display = Display { width:64, height:48, safe:[0,0,64,48], background:[0,0,64,48],
            view_areas:Vec::new(), initial_appearance:(None, None), uuid:AUX.into(), encoder_fps:2, declared_max_fps:None, initial_map:None, initial_other_content:false, suggest_urls:Vec::new(), bmw_instrument:false, id9_dual_panel:false };
        let (commands, rx) = test_commands(Instant::now());
        let worker = tokio::spawn(run(vec![display], f.session.clone(), rx, |_, _, _| Some(FixtureMap), ready_map, None, false));
        let request = command(AUX,MAP_URL);
        let pipeline = &f.session.params.pipeline;
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let main_sender = async |id| {
            let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            let (peer,_) = listener.accept().await.unwrap();
            let mut sender = ScreenSender::new(socket.into_split().1, ScreenCipher::ChaCha([1;32]), 64, 48, false);
            sender.attach_diagnostics(pipeline.clone(), id);
            (sender,peer)
        };
        let (mut main, _peer) = main_sender(47).await;
        commands.handle("showUI", &request);
        main.send_video_annexb(&[0,0,1,0x41,9],1000).await.unwrap();

        assert!(timeout(Duration::from_millis(50), f.car.peek(&mut [0])).await.is_err());
        main.send_video_annexb(SAMPLE,2000).await.unwrap();
        commands.handle("forceKeyFrame", &request);
        let setup = read(&mut f.car).await;
        assert!(setup.first_line.starts_with("SETUP "));
        let body = bplist::parse(&setup.body).unwrap();
        let aux = setup_stream::select(&body,111,false).unwrap();
        assert_eq!(aux.get("uuid").and_then(Value::as_str), Some(AUX));
        reply(&mut f.car, &setup, 400, &[]).await;

        // A late write on the old connection must not release SETUP for its successor.
        let (mut replacement, _peer2) = main_sender(48).await;
        main.reset_source();
        main.send_video_annexb(SAMPLE,3000).await.unwrap();
        commands.handle("stopUI", &request);
        commands.handle("showUI", &request);
        expect_no_setup(&mut f.car, &setup).await;
        replacement.send_video_annexb(SAMPLE,4000).await.unwrap();
        drop(main);
        commands.handle("forceKeyFrame", &request);
        let setup = read(&mut f.car).await;
        assert!(setup.first_line.starts_with("SETUP "));
        reply(&mut f.car, &setup, 400, &[]).await;

        f.session.install(replacement).await.unwrap();
        let (ack, paused) = tokio::sync::oneshot::channel();
        f.session.commands.send(crate::screen_session::ScreenCommand::Pause(ack)).await.unwrap();
        paused.await.unwrap();
        commands.handle("stopUI", &request);
        commands.handle("showUI", &request);
        expect_no_setup(&mut f.car, &setup).await;
        drop(commands);
        worker.await.unwrap();
    }
    #[tokio::test]
    async fn independent_avc_frame_is_written_with_its_own_connection_key() {
        use tokio::{io::AsyncReadExt, net::{TcpListener, TcpStream}};
        let sample = SAMPLE;
        let display = Display { width:64, height:48, safe:[0,0,64,48], background:[0,0,64,48],
            view_areas:Vec::new(), initial_appearance:(None, None), uuid:AUX.into(), encoder_fps:2, declared_max_fps:None, initial_map:None, initial_other_content:false, suggest_urls:Vec::new(), bmw_instrument:false, id9_dual_panel:false };
        assert!(first_idr(sample, &display));
        assert!(!first_idr(sample, &aux()));
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer, _) = listener.accept().await.unwrap();
        let shared = [9;32];
        let key = airplay::stream_key(&shared, 11101);
        let mut sender = ScreenSender::new(socket.into_split().1, ScreenCipher::ChaCha(key), 64, 48, false);
        sender.mark_instrument_map();
        sender.set_ownership(Arc::new(AtomicBool::new(true)));
        sender.send_video_annexb(sample, 1000).await.unwrap();
        drop(sender);
        for expected_opcode in [1,0] {
            let mut header = [0u8;128];
            peer.read_exact(&mut header).await.unwrap();
            assert_eq!(header[4], expected_opcode);
            let mut body = vec![0;u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];
            peer.read_exact(&mut body).await.unwrap();
            if expected_opcode == 1 {
                assert_eq!(crate::h264::avcc_dimensions(&body), Some((64,48)));
            } else {
                let nonce = crate::crypto::nonce64(0);
                let plain = crate::crypto::chacha_open(&key, &nonce, &body, &header).unwrap();
                let idr = crate::screen::annexb_nals(sample).pop().unwrap();
                assert_eq!(&plain[4..], idr);
                assert!(crate::crypto::chacha_open(&airplay::stream_key(&shared, 11001), &nonce, &body, &header).is_err());
            }
        }
    }
    #[test]
    fn declaration_requires_unique_separate_instruments_and_valid_dimensions() {
        let selected = aux();
        assert_eq!(selected.uuid,AUX);
        assert_eq!((selected.width, selected.height), (1280, 720));
        assert_eq!(selected.safe,[0,0,1280,720]);
        assert_eq!(selected.encoder_fps,2);
        let mut limited = display(111,AUX);
        if let Value::Dict(fields) = &mut limited { fields.push((Value::str("maxFPS"),Value::int(1))); }
        assert_eq!(declared(vec![display(110,MAIN), limited]).unwrap().encoder_fps,1);
        for entries in [vec![display(110,MAIN)],vec![display(111,AUX)],
            vec![display(110,MAIN),display(111,MAIN)],vec![display(110,MAIN),display(111,"no uuid")],
            vec![display(110,MAIN),display(111,&MAIN.replace('-', ""))],
            vec![display(110,MAIN),display(111,AUX),display(111,AUX)]] { assert!(declared(entries).is_none()); }
        let area = Value::dict(vec![("widthPixels",Value::int(900)),("heightPixels",Value::int(600)),
            ("safeArea",Value::dict(vec![("originXPixels",Value::int(40)),("originYPixels",Value::int(60)),
                ("widthPixels",Value::int(800)),("heightPixels",Value::int(480))]))]);
        let mut screen=display(111,AUX);
        if let Value::Dict(fields)=&mut screen { fields.push((Value::str("viewAreas"),Value::array(vec![area]))); }
        assert_eq!(declared(vec![display(110,MAIN),screen]).unwrap().safe,[40,60,800,480]);
    }

    #[test]
    fn multiple_instruments_wait_for_the_receiver_and_fence_commands_per_uuid() {
        let other = "821f1dc7-ef23-403b-a660-190625f6ae15";
        let mut first = display(111, AUX);
        if let Value::Dict(fields) = &mut first { fields.push((Value::str("initialURL"), Value::str(MAP_URL))); }
        let info = Value::dict(vec![("displays", Value::array(vec![display(110, MAIN), first, display(111, other)]))]);
        let displays = Offer::AwaitingDisplays.resolve(&info, &accepted_alt_screen()).unwrap();
        assert_eq!(displays.len(), 2);
        assert!(displays.iter().all(|display| display.initial_map.is_none()));
        let ingress = Ingress::default();
        let since = Instant::now();
        let at = |millis| since + Duration::from_millis(millis);
        ingress.queue("showUI", &command(AUX, MAP_URL), at(1), || true);
        ingress.queue("showUI", &command(other, MAP_URL), at(2), || true);
        ingress.queue("stopUI", &command(other, ""), at(3), || true);
        let rx = ingress.attach_displays(displays.into_iter().map(|d| d.uuid).collect(), since, Request::default());
        assert!(!rx.borrow().has_live_grant());

        ingress.queue("showUI", &command(other, MAP_URL), at(4), || true);
        assert_eq!(rx.borrow().display_index, Some(1));
        let grant = rx.borrow().grant.clone().unwrap();
        ingress.queue("stopUI", &command(AUX, ""), at(7), || true);
        ingress.queue("showUI", &command(AUX, MAP_URL), at(6), || true);
        assert!(grant.load(Ordering::Acquire));
        assert_eq!(rx.borrow().display_index, Some(1));
        ingress.queue("showUI", &command(AUX, MAP_URL), at(8), || true);
        assert!(!grant.load(Ordering::Acquire));
        assert_eq!(rx.borrow().display_index, Some(0));
        assert!(rx.borrow().has_live_grant());
    }

    #[test]
    fn instrument_initial_view_area_selects_its_declared_safe_rectangle() {
        let mut instrument = display(111, AUX);
        let area = |width| Value::dict(vec![("widthPixels", Value::int(width)), ("heightPixels", Value::int(600))]);
        if let Value::Dict(fields) = &mut instrument {
            fields.push((Value::str("viewAreas"), Value::array(vec![area(900), area(800)])));
            fields.push((Value::str("initialViewArea"), Value::int(1)));
        }
        let panel = declared(vec![display(110, MAIN), instrument]).unwrap();
        assert_eq!(panel.safe, [0, 0, 800, 600]);
        let ingress = Ingress::default();
        ingress.configure_views(std::slice::from_ref(&panel));
        let update = |uuid: &str, index| Value::dict(vec![("uuid", Value::str(uuid)), ("viewAreaIndex", Value::int(index))]);
        let early = Instant::now();
        let late = early + Duration::from_millis(1);
        assert_eq!(ingress.update_area(&update(AUX, 0), early), Some(true));
        let rx = ingress.attach(panel.uuid.clone(), early, Request::default());
        assert_eq!(rx.borrow().presentation(&panel).safe, [0, 0, 900, 600]);
        assert!(!rx.borrow().has_live_grant());
        let rev = rx.borrow().options_revision;
        assert_eq!(ingress.update_area(&update(MAIN, 1), late), None);
        assert_eq!(ingress.update_area(&update(AUX, 2), late + Duration::from_millis(1)), Some(false));
        assert_eq!(rx.borrow().options_revision, rev);
        assert_eq!(ingress.update_area(&update(AUX, 1), late), Some(true));
        assert_eq!(ingress.update_area(&update(AUX, 0), early), Some(true));
        assert_eq!(rx.borrow().presentation(&panel).safe, panel.safe);
        assert_eq!(rx.borrow().options_revision, rev + 1);
        assert!(!ingress.appearance(MAIN, true, true, late));
        assert!(ingress.appearance(AUX, true, true, late));
        ingress.appearance(AUX, true, false, early);
        assert!(ingress.appearance(AUX, false, false, early));
        ingress.set_legacy_night(false);
        let current = rx.borrow();
        let p = current.presentation(&panel);
        assert_eq!(p.ui_night.or(p.legacy_night), Some(false));
        assert_eq!(p.map_night.or(p.legacy_night), Some(true));
        assert!(!current.has_live_grant());
    }

    #[test]
    fn changing_view_only_suppresses_a_clear_timeout_before_the_first_byte() {
        let first = || io::Error::new(io::ErrorKind::TimedOut, InstrumentFirstWriteTimeout);
        assert!(matches!(MapWrite::clear_written(Err(first()), false), Ok(false)));
        assert!(MapWrite::clear_written(Err(first()), true).is_err());
        for current in [false, true] {
            assert!(matches!(MapWrite::clear_written(Ok(MapWrite::Checked(true)), current), Ok(true)));
            assert!(matches!(MapWrite::clear_written(Ok(MapWrite::Checked(false)), current), Ok(false)));
            assert!(MapWrite::clear_written(Err(io::ErrorKind::TimedOut.into()), current).is_err());
            assert!(MapWrite::clear_written(Err(io::ErrorKind::BrokenPipe.into()), current).is_err());
        }
    }

    #[test]
    fn capture_loss_does_not_clear_a_replacement_view() {
        let mut loss = MapCaptureLoss::default();
        let start = Instant::now();
        let due = start + Duration::from_secs(2);
        loss.select(1, 2, 3);
        for next in [(2, 2, 3), (2, 3, 3), (2, 3, 4), (2, 3, 5)] {
            let (card, scene, options) = loss.view.unwrap();
            loss.since = Some(start);
            loss.select(card, scene, options);
            assert!(!loss.due(due - Duration::from_millis(1)));
            assert!(loss.due(due));
            loss.cleared = true;
            assert!(!loss.due(due));
            loss.select(next.0, next.1, next.2);
            assert!(!loss.cleared && loss.since.is_none() && !loss.due(due));
        }
    }

    #[test]
    fn live_performance_reports_only_completed_pictures_and_resets_the_window() {
        let mut perf = MapPerformance::default();
        let ok = Ok(MapWrite::Checked(true));
        for us in 1..=20 {
            perf.observe((42, 9), &ok, Some(Duration::from_micros(us)));
        }
        perf.observe((42, 9), &ok, None); // configuration only
        for failure in [Ok(MapWrite::Checked(false)), Ok(MapWrite::Unverified), Err(io::ErrorKind::TimedOut.into())] {
            perf.observe((42, 9), &failure, None);
        }
        perf.verifier_wait = Duration::from_millis(78);
        let line = perf.report(Duration::from_secs(4));
        assert!(line.contains("verifier_wait_ms=78"));
        assert!(line.contains("card=42 scene=9 window_ms=4000 live_fps=5.00"));
        assert!(line.contains("tcp_write=20/10/19/20"));
        assert!(line.contains("unverified=1 skipped=2 write_errors=1"));
        perf.observe((42, 10), &ok, Some(Duration::from_micros(500)));
        perf.observe((43, 11), &ok, Some(Duration::from_micros(700)));
        let line = perf.report(Duration::from_secs(1));
        assert!(line.contains("source=mixed") && !line.contains("card="));
        assert!(line.contains("tcp_write=2/600/700/700"));
        assert!(line.contains("unverified=0 skipped=0 write_errors=0"));
        assert!(line.contains("verifier_wait_ms=0"));
        let empty = perf.report(Duration::ZERO);
        assert!(empty.contains("source=none") && empty.contains("live_fps=0.00") && empty.contains("tcp_write=-"));
    }

    #[test]
    fn stalled_source_diagnostics_bound_p95_storage_but_keep_whole_window_mean_and_peak() {
        let mut stage = MapStage::default();
        for us in [900, 100] {
            for _ in 0..MapStage::LIMIT { stage.add(Duration::from_micros(us)); }
        }
        assert_eq!(stage.recent_us.len(), MapStage::LIMIT);
        assert_eq!(stage.report(), format!("{}/500/100/900", 2 * MapStage::LIMIT));
        assert_eq!(stage.report(), "-");
    }

    #[test]
    fn positioning_strip_does_not_relax_canvas_view_or_bounds_checks() {
        let full = [0, 0, 1088, 480];
        let panel = |view, safe| declared(vec![display(110, MAIN), idc23_panel(1, BMW_IC_UUID, 1088, 480, view, safe)]);
        let strip = [534, 72, 8, 368];
        let ic = panel(full, strip).unwrap();
        assert_eq!((ic.width, ic.height, ic.encoder_fps), (1088, 480, 5));
        assert_eq!(ic.background, full.map(|v| v as i32));
        assert_eq!(ic.safe, strip.map(|v| v as i32));
        assert!(panel([4, 2, 64, 48], [60, 34, 8, 16]).is_some());
        for bad in [[534, 72, 7, 368], [534, 72, 8, 15], [1081, 0, 8, 16], [0, 465, 8, 16]] {
            assert!(panel(full, bad).is_none());
        }
        for view in [[0, 0, 63, 48], [0, 0, 64, 47], [1, 0, 64, 48], [0, 1, 64, 48]] {
            assert!(panel(view, [0, 0, 8, 16]).is_none());
        }
        assert!(declared(vec![display(110, MAIN), idc23_panel(1, AUX, 63, 48, [0,0,63,48], [0,0,8,16])]).is_none());
    }

    #[test]
    fn generic_instrument_map_background_fills_each_view_and_keeps_its_safe_area() {
        let rect = |[x, y, w, h]: [i64; 4]| vec![
            ("originXPixels", Value::int(x)), ("originYPixels", Value::int(y)),
            ("widthPixels", Value::int(w)), ("heightPixels", Value::int(h)),
        ];
        let view = |viewport, safe, draw_ui_outside: Option<bool>| {
            let mut view = rect(viewport);
            let mut bounds = rect(safe);
            if let Some(flag) = draw_ui_outside {
                bounds.push(("drawUIOutsideSafeArea", Value::Bool(flag)));
            }
            view.push(("safeArea", Value::dict(bounds)));
            Value::dict(view)
        };
        let full = [0, 0, 1280, 720];
        let visible = [140, 120, 940, 540];
        let views = [(full, [80, 60, 1120, 600], None),
            (visible, [534, 192, 8, 368], Some(false)),
            (visible, [200, 192, 780, 390], Some(false)),
            (visible, [540, 240, 8, 16], Some(true)),
            (visible, [250, 220, 600, 320], Some(true))];
        let instrument = Value::dict(vec![
            ("type", Value::int(111)), ("uuid", Value::str(AUX)),
            ("widthPixels", Value::int(1280)), ("heightPixels", Value::int(720)),
            ("initialViewArea", Value::int(0)),
            ("viewAreas", Value::array(views.iter().map(|&(viewport, safe, flag)| view(viewport, safe, flag)).collect())),
        ]);
        let panel = declared(vec![display(110, MAIN), instrument]).unwrap();
        let ingress = Ingress::default();
        ingress.configure_views(std::slice::from_ref(&panel));
        let now = Instant::now();
        let request = ingress.attach(panel.uuid.clone(), now, Request::default());
        assert_eq!((panel.width, panel.height), (1280, 720));
        assert_eq!(panel.background, full.map(|v| v as i32));
        for (index, (background, safe, _)) in views.into_iter().enumerate() {
            let update = Value::dict(vec![("uuid", Value::str(AUX)), ("viewAreaIndex", Value::int(index as i64))]);
            assert_eq!(ingress.update_area(&update, now + Duration::from_millis(index as u64)), Some(true));
            let state = request.borrow();
            let presentation = state.presentation(&panel);
            assert_eq!(presentation.safe, safe.map(|v| v as i32));
            assert_eq!(presentation.background, background.map(|v| v as i32));
            assert!(!state.has_live_grant());
        }
    }

    #[test]
    fn diplay_instrument_uses_the_receivers_display_and_map_selection_in_every_profile() {
        let main = "b7e6c5a0-1111-4000-8000-000000000001";
        let instrument = "b7e6c5a0-2222-4000-8000-000000000002";
        let mut map = display(111, instrument);
        let Value::Dict(fields) = &mut map else { unreachable!() };
        fields.push((Value::str("initialURL"), Value::str(MAP_URL)));
        let info = Value::dict(vec![
            ("name", Value::str("Beam Pro")), ("manufacturer", Value::str("xcertplay")),
            ("displays", Value::array(vec![display(110, main), map])),
        ]);
        for offer in [Offer::BmwInstrument, Offer::AwaitingDisplays] {
            let resolved = offer.resolve(&info, &accepted_alt_screen()).expect("declared DiPlay map");
            assert_eq!(resolved.len(), 1);
            assert_eq!(resolved[0].uuid, instrument);
            assert_eq!(resolved[0].initial_map, Some(0));
            assert!(!resolved[0].bmw_instrument);
            assert!(resolved[0].suggest_urls.is_empty());
        }
        // An unknown screen UUID alone does not identify a receiver before pairing.
        let partial = Value::dict(vec![("displays", Value::array(vec![
            display(110, MAIN), display(111, instrument),
        ]))]);
        assert!(Offer::BmwInstrument.advertises_bmw_urls(&partial));
        assert!(!Offer::BmwInstrument.advertises_bmw_urls(&info));
    }

    #[test]
    fn other_bmw_instruments_require_their_own_map_grant_and_never_target_stage() {
        // A Stage entry on an MGU must not become a map just because its advertised name matches.
        let mgu = Value::dict(vec![("name", Value::str("DiPlay")),
            ("displays", Value::array(vec![display(110, MAIN), display(111, BMW_STAGE_UUID)]))]);
        assert!(Offer::BmwInstrument.resolve(&mgu, &accepted_alt_screen()).is_none());
        assert!(Offer::AwaitingDisplays.resolve(&mgu, &accepted_alt_screen()).is_none());

        let mut unknown = display(111, AUX);
        let Value::Dict(fields) = &mut unknown else { unreachable!() };
        fields.push((Value::str("initialURL"), Value::str("maps:/car/instrumentcluster/instructioncard")));
        let info = Value::dict(vec![("displays", Value::array(vec![
            display(110, MAIN), display(111, BMW_STAGE_UUID), unknown,
        ]))]);
        let displays = Offer::BmwInstrument.resolve(&info, &accepted_alt_screen()).unwrap();
        assert_eq!(displays.len(), 1);
        assert_eq!(displays[0].uuid, AUX);
        assert_eq!(displays[0].initial_map, None);
        let ingress = Ingress::default();
        let since = Instant::now();
        let rx = ingress.attach_displays(vec![displays[0].uuid.clone()], since, Request::default());
        for (i, (command_type, target, url, granted)) in [
            ("showUI", BMW_STAGE_UUID, MAP_URL, false),
            ("showUI", AUX, MAP_URL, true),
            ("showUI", AUX, "maps:/car/instrumentcluster/instructioncard", false),
            ("showUI", AUX, MAP_URL, true),
            ("showUI", AUX, INSTRUMENT_ROOT, true),
            ("showUI", AUX, MAP_URL, true),
            ("stopUI", AUX, "", false),
        ].into_iter().enumerate() {
            let body = if command_type == "stopUI" {
                Value::dict(vec![("params", Value::dict(vec![("uuid", Value::str(target))]))])
            } else { command(target, url) };
            ingress.queue(command_type, &body, since + Duration::from_millis(i as u64), || true);
            assert_eq!(rx.borrow().has_live_grant(), granted);
        }
    }

    #[test]
    fn bmw_info_keeps_wire_order_and_known_options_in_diagnostics() {
        let info = Value::dict(vec![("altScreenSuggestUIURLs", Value::array(vec![
            Value::str(BMW_MAP_URL), Value::str("stage:/private?key=secret"),
            Value::str(INSTRUMENT_ROOT), Value::str(BMW_MAP_URL),
        ]))]);
        assert_eq!(bmw_suggestion_list(&info),
            format!("count=4 first=[{BMW_MAP_URL:?}, \"<other_url>\", {INSTRUMENT_ROOT:?}, {BMW_MAP_URL:?}]"));
    }

    #[test]
    fn bmw_instrument_uses_only_the_authenticated_ic_and_ignores_stage_show_ui() {
        let reply = accepted_alt_screen();
        let stage_only = Value::dict(vec![("displays", Value::array(vec![
            display(110, MAIN), display(111, BMW_STAGE_UUID),
        ]))]);
        assert!(Offer::BmwInstrument.resolve(&stage_only, &reply).is_none());
        let info = Value::dict(vec![("displays", Value::array(vec![
            display(110, MAIN), display(111, BMW_STAGE_UUID), display(111, &BMW_IC_UUID.to_uppercase()),
            display(111, AUX),
        ]))]);
        let displays = Offer::BmwInstrument.resolve(&info, &reply).unwrap();
        assert_eq!(displays.len(), 1);
        assert!(same_uuid(&displays[0].uuid, BMW_IC_UUID));
        assert_eq!(displays[0].suggest_urls, [INSTRUMENT_ROOT, MAP_URL]);
        let mut explicit = info.clone();
        let Value::Dict(fields) = &mut explicit else { unreachable!() };
        fields.push((Value::str("altScreenSuggestUIURLs"), Value::array(vec![])));
        assert!(Offer::BmwInstrument.resolve(&explicit, &reply).unwrap()[0].suggest_urls.is_empty());
        let Value::Dict(fields) = &mut explicit else { unreachable!() };
        fields.last_mut().unwrap().1 = Value::array(vec![Value::str(BMW_MAP_URL)]);
        assert_eq!(Offer::BmwInstrument.resolve(&explicit, &reply).unwrap()[0].suggest_urls, [MAP_URL]);
        let Value::Dict(fields) = &mut explicit else { unreachable!() };
        fields.last_mut().unwrap().1 = Value::array(vec![Value::str(MAP_URL), Value::str("stage:/"),
            Value::str(INSTRUMENT_ROOT)]);
        assert_eq!(Offer::BmwInstrument.resolve(&explicit, &reply).unwrap()[0].suggest_urls, [MAP_URL, INSTRUMENT_ROOT]);
        let ingress = Ingress::default();
        let since = Instant::now();
        let rx = ingress.attach_displays(vec![displays[0].uuid.clone()], since, Request::default());
        ingress.queue("showUI", &command(BMW_STAGE_UUID, MAP_URL), since, || true);
        assert!(!rx.borrow().has_live_grant());
        ingress.queue("showUI", &command(BMW_IC_UUID, MAP_URL), since + Duration::from_millis(1), || true);
        let grant = rx.borrow().grant.clone().unwrap();
        ingress.queue("showUI", &command(BMW_STAGE_UUID, BMW_MAP_URL), since + Duration::from_millis(2), || true);
        assert!(grant.load(Ordering::Acquire));
        assert!(Arc::ptr_eq(&grant, rx.borrow().grant.as_ref().unwrap()));
    }

    #[test]
    fn early_bmw_ic_show_survives_ordinary_ui_queue_pressure() {
        let ingress = Ingress::default();
        let since = Instant::now();
        ingress.queue("showUI", &command(BMW_IC_UUID, MAP_URL), since, || true);
        for offset in 1..=64 {
            ingress.queue("stopUI", &command(MAIN, ""), since + Duration::from_millis(offset), || true);
        }
        let requests = ingress.attach(BMW_IC_UUID.into(), since, Request::default());
        assert!(requests.borrow().has_live_grant());
    }

    #[test]
    fn main_and_non_ui_commands_leave_the_instrument_diagnostic_budget_available() {
        let ingress = Ingress::default();
        let now = Instant::now();
        for _ in 0..20 {
            ingress.queue("iAPSendMessage", &Value::Null, now, || panic!("non-UI request registered"));
            ingress.queue("showUI", &command(MAIN, "music:"), now, || true);
        }
        assert_eq!(ingress.trace_count.load(Ordering::Relaxed), 0);
        ingress.queue("stopUI", &command(BMW_STAGE_UUID, ""), now, || panic!("Stage request registered"));
        assert_eq!(ingress.trace_count.load(Ordering::Relaxed), 1);
    }

    #[tokio::test]
    async fn changing_instrument_uuid_cleans_the_selected_stream_before_setting_up_the_next() {
        use crate::screen_resource::tests::{read, reply};
        use tokio::{io::AsyncReadExt, time::timeout};
        let other = "821f1dc7-ef23-403b-a660-190625f6ae15";
        let (mut f, info, _main, _peer) = fixture_with_live_main(false).await;
        let first = Display::declared(&info).unwrap();
        let second = Display { uuid: other.into(), ..first.clone() };
        let ingress = Ingress::default();
        let rx = ingress.attach_displays(vec![AUX.into(), other.into()], Instant::now(), Request::default());
        let worker = tokio::spawn(run(vec![first, second], f.session.clone(), rx, |_, _, _| Some(FixtureMap), ready_map, None, false));
        let mut byte = [0];
        assert!(timeout(Duration::from_millis(50), f.car.read(&mut byte)).await.is_err());
        ingress.queue("showUI", &command(other, MAP_URL), Instant::now(), || true);
        let setup = read(&mut f.car).await;
        assert!(setup.first_line.starts_with("SETUP "));
        let stream = |body: &[u8]| setup_stream::select(&bplist::parse(body).unwrap(), 111, false).unwrap().clone();
        assert_eq!(stream(&setup.body).get("uuid"), Some(&Value::str(other)));

        ingress.queue("showUI", &command(AUX, MAP_URL), Instant::now(), || true);
        let allocated = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(111)), ("uuid", Value::str(other)), ("dataPort", Value::int(4400)),
        ])]))]));
        reply(&mut f.car, &setup, 200, &allocated).await;
        let teardown = read(&mut f.car).await;
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        assert_eq!(stream(&teardown.body).get("uuid"), Some(&Value::str(other)));
        assert!(timeout(Duration::from_millis(50), f.car.read(&mut byte)).await.is_err());
        reply(&mut f.car, &teardown, 200, &[]).await;
        let next = read(&mut f.car).await;
        assert!(next.first_line.starts_with("SETUP "));
        assert_eq!(stream(&next.body).get("uuid"), Some(&Value::str(AUX)));
        reply(&mut f.car, &next, 400, &[]).await;
        ingress.disable();
        worker.await.unwrap();
    }
    #[test]
    fn only_navigation_url_grants_the_auxiliary_uuid_and_stop_revokes_all_old_work() {
        let (commands, rx) = test_commands(Instant::now());
        assert!(!commands.handle("showUI",&command(MAIN,MAP_URL)));
        assert!(!commands.handle("forceKeyFrame",&command(MAIN,"")));
        assert!(commands.handle("showUI",&command(AUX,"unrelated")));
        assert!(rx.borrow().grant.is_none());
        assert!(commands.handle("showUI",&command(AUX,MAP_URL)));
        let old=rx.borrow().grant.clone().unwrap();
        assert!(commands.handle("showUI",&command(AUX,MAP_URL)));
        assert!(Arc::ptr_eq(&old,rx.borrow().grant.as_ref().unwrap()));
        assert!(commands.handle("forceKeyFrame",&command(AUX,"")));
        assert_eq!(rx.borrow().keyframe,1);
        assert!(commands.handle("stopUI",&command(AUX,MAP_URL)));
        assert!(!old.load(Ordering::Acquire));
        assert!(commands.handle("showUI",&command(AUX,MAP_URL)));
        let next=rx.borrow().grant.clone().unwrap();
        assert!(!Arc::ptr_eq(&old,&next));
        next.store(false,Ordering::Release);
        assert!(commands.handle("showUI",&command(AUX,MAP_URL)));
        let retry=rx.borrow().grant.clone().unwrap();
        drop(commands);
        assert!(!retry.load(Ordering::Acquire));
        assert!(!Commands::default().handle("stopUI",&command(MAIN,"")));
        assert!(Commands { ids:vec![AUX.into()],ingress:None }.handle("forceKeyFrame",&command(AUX,"")));
    }

    fn test_commands(since: Instant) -> (Commands, watch::Receiver<Request>) {
        let ingress = Arc::new(Ingress::default());
        let receiver = ingress.attach(AUX.into(), since, Request::default());
        (Commands { ids: vec![AUX.into()], ingress: Some(ingress) }, receiver)
    }

    #[test]
    fn late_display_commands_cannot_restore_or_revoke_the_newer_selection() {
        let first = Instant::now();
        let (commands, rx) = test_commands(first);
        let stop = command(AUX, "");
        let show = command(AUX, MAP_URL);
        assert!(commands.handle_test_at("stopUI", &stop, first + Duration::from_millis(2)));
        assert!(commands.handle_test_at("showUI", &show, first + Duration::from_millis(1)));
        assert!(rx.borrow().grant.is_none());
        assert!(commands.handle_test_at("showUI", &show, first + Duration::from_millis(3)));
        let new = rx.borrow().grant.clone().unwrap();
        assert!(commands.handle_test_at("showUI", &show, first + Duration::from_millis(5)));
        assert!(commands.handle_test_at("stopUI", &stop, first + Duration::from_millis(4)));
        assert!(!commands.handle_test_at("stopUI", &command(MAIN, ""), first + Duration::from_millis(7)));
        assert!(Arc::ptr_eq(&new, rx.borrow().grant.as_ref().unwrap()));
        assert!(new.load(Ordering::Acquire));
        assert!(commands.handle_test_at("stopUI", &stop, first + Duration::from_millis(6)));
        assert!(!new.load(Ordering::Acquire));
    }

    #[test]
    fn response_port_and_teardown_can_only_select_the_addressed_type111_stream() {
        let d=aux();
        let body=|fields| Value::dict(vec![("streams",Value::array(vec![Value::dict(fields)]))]);
        let decode=|fields| response_port(&body(fields), d.slot(123, false));
        assert_eq!(decode(vec![("type",Value::int(111)),("dataPort",Value::int(4400))]),Ok(4400));
        for port in [Value::str("4400"), Value::real(4400.0)] {
            assert_eq!(decode(vec![("type",Value::int(111)),("dataPort",port),("streamConnectionID",Value::int(123))]),Ok(4400));
        }
        for extra in [("uuid",Value::str(MAIN)),("streamConnectionID",Value::int(124)),("streamConnectionID",Value::str("123"))] {
            assert!(decode(vec![("type",Value::int(111)),("dataPort",Value::int(4400)),extra]).is_err());
        }
        for port in [-1,0,65536] { assert!(decode(vec![("type",Value::int(111)),("dataPort",Value::int(port))]).is_err()); }
        assert!(decode(vec![("type",Value::int(110)),("dataPort",Value::int(4400))]).is_err());
        assert!(decode(vec![("dataPort",Value::int(4400))]).is_err());
        // Alternate type encodings apply to /info declarations only.
        for kind in [Value::str("111"), Value::real(111.0)] {
            let data = body(vec![("type", kind), ("dataPort", Value::int(4400))]);
            assert!(response_port(&data, d.slot(123, false)).is_err());
            let mut ack = crate::rtsp::parse_rtsp_messages(&mut b"RTSP/1.0 200 OK\r\n\r\n".to_vec()).unwrap().remove(0);
            ack.body = bplist::encode(&data);
            assert!(validate_teardown(&ack, d.slot(123, false), false).is_err());
        }
        for connection in [None,Some(123)] {
            let wire=bplist::parse(&stream_body(AUX,connection)).unwrap();
            let streams=wire.get("streams").unwrap().as_array().unwrap();
            assert_eq!(streams.len(),1);
            assert_eq!(streams[0].get("type").and_then(Value::as_int),Some(111));
            assert_eq!(streams[0].get("uuid").and_then(Value::as_str),Some(AUX));
            assert_eq!(streams[0].get("streamConnectionID").and_then(Value::as_int),connection);
        }
        assert!(!first_idr(&[0,0,1,0x67,0,0,1,0x68,0,0,1,0x65],&d));
    }
}
