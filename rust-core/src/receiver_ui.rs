use crate::bplist::Value;
use serde_json::{json, Value as Json};
use std::time::Instant;

#[derive(Default)]
pub(crate) struct AppearanceOrder {
    ui: Option<Instant>,
    map: Option<Instant>,
}

impl AppearanceOrder {
    pub(crate) fn accept(&mut self, map: bool, at: Instant) -> bool {
        accept_timestamp(if map { &mut self.map } else { &mut self.ui }, at)
    }
}

pub(crate) fn accept_timestamp(last: &mut Option<Instant>, at: Instant) -> bool {
    if last.is_some_and(|previous| at < previous) { return false; }
    *last = Some(at);
    true
}

const LIMITED_ELEMENTS: [&str; 5] =
    ["softKeyboard", "softPhoneKeypad", "nonMusicLists", "musicLists", "japanMaps"];

fn flag(value: &Value) -> Option<bool> {
    value.as_bool().or_else(|| match value.as_int()? {
        0 => Some(false), 1 => Some(true), _ => None,
    })
}

// Text aliases belong only to the vehicle-wide nightMode field. Per-display
// appearance enums and vehicle capability flags retain their numeric schema.
fn night_flag(value: &Value) -> Option<bool> {
    let Value::String(text) = value else { return flag(value); };
    let text = text.trim();
    if text == "1" || text.eq_ignore_ascii_case("true") || text.eq_ignore_ascii_case("night") {
        Some(true)
    } else if text == "0" || text.eq_ignore_ascii_case("false") || text.eq_ignore_ascii_case("day") {
        Some(false)
    } else {
        None
    }
}

pub(crate) fn initial_night(info: &Value) -> Option<bool> {
    night_flag(info.get("nightMode")?)
}

pub(crate) fn night_command(command: &Value) -> Option<bool> {
    // Legacy events use nonzero integers for true. Decode before falling back
    // to params so an invalid top-level field cannot hide a valid nested value.
    let decode = |fields: &Value| match fields.get("nightMode")? {
        Value::Int(n) => Some(*n != 0),
        value => night_flag(value),
    };
    decode(command).or_else(|| command.get("params").and_then(decode))
}

const VEHICLE_FIELDS: [&str; 2] = ["ElectronicTollCollection", "NavigationAidedDriving"];

// R14G17 sends params.vehicleInformation, with an active flag per feature.
// Ignore unknown extensions and never forward the raw vehicle dictionary.
pub(crate) fn vehicle_flags(value: &Value) -> Option<[Option<bool>; 2]> {
    let info = field(value, "vehicleInformation")?;
    info.as_dict()?;
    let mut flags = [None; 2];
    for (i, key) in VEHICLE_FIELDS.iter().enumerate() {
        if let Some(feature) = info.get(key) {
            flags[i] = Some(flag(feature.get("active")?)?);
        }
    }
    Some(flags)
}

#[derive(Default)]
pub(crate) struct VehicleUpdates {
    // The event and control readers can deliver partial updates out of order.
    last: [Option<Instant>; 2],
}

impl VehicleUpdates {
    pub(crate) fn update(&mut self, value: &Value, at: Instant) -> Option<Json> {
        let flags = vehicle_flags(value)?;
        let mut payload = json!({});
        for (i, active) in flags.into_iter().enumerate() {
            if let Some(active) = active {
                if accept_timestamp(&mut self.last[i], at) {
                    payload[VEHICLE_FIELDS[i]] = Json::Bool(active);
                }
            }
        }
        (!payload.as_object()?.is_empty()).then_some(payload)
    }
}

fn field<'a>(value: &'a Value, key: &str) -> Option<&'a Value> {
    value.get("params").and_then(|params| params.get(key)).or_else(|| value.get(key))
}

// HCP3 advertises extended hexadecimal display identifiers. Keep the entire
// wire value, including both extensions, for routing and SETUP.
pub(crate) fn validate_screen_uuid(id: &str) -> Result<(), &'static str> {
    if let Ok(uuid) = uuid::Uuid::parse_str(id) {
        return if uuid.is_nil() { Err("uuid_nil") } else { Ok(()) };
    }
    if !matches!(id.len(), 58 | 60) || !id.bytes().enumerate().all(|(i,b)| {
        if matches!(i, 16 | 25 | 30 | 35) { b == b'-' } else { b.is_ascii_hexdigit() }
    }) { return Err("uuid_invalid"); }
    if id.bytes().all(|b| matches!(b, b'0' | b'-')) { return Err("uuid_nil"); }
    Ok(())
}

pub(crate) fn same_uuid(a: &str, b: &str) -> bool {
    a.eq_ignore_ascii_case(b) || uuid::Uuid::parse_str(a).ok()
        .zip(uuid::Uuid::parse_str(b).ok()).is_some_and(|(a, b)| a == b)
}

pub(crate) fn display_target(command: &Value) -> Result<Option<String>, ()> {
    let decode = |value| crate::airplay::uuid_text(Some(value)).ok_or(());
    let nested = command.get("params").and_then(|p| p.get("uuid")).map(decode).transpose()?;
    let top = command.get("uuid").map(decode).transpose()?;
    if let (Some(a), Some(b)) = (&nested, &top) {
        if !same_uuid(a,b) { return Err(()); }
    }
    Ok(nested.or(top))
}

pub(crate) fn main_target(command: &Value, main_uuid: Option<&str>) -> bool {
    match display_target(command) {
        Ok(None) => true,
        Ok(Some(target)) => main_uuid.is_some_and(|main| same_uuid(main, &target)),
        Err(()) => false,
    }
}

fn resolved_mode(fields: &Value, mode: &str, setting: &str) -> Option<bool> {
    if fields.get(setting).is_some_and(|v| !matches!(v.as_int(), Some(0..=2))) { return None; }
    match fields.get(mode)?.as_int()? { 0 => Some(false), 1 => Some(true), _ => None }
}

pub(crate) fn declared_appearance(display: &Value) -> (Option<bool>, Option<bool>) {
    (resolved_mode(display, "uiAppearanceMode", "uiAppearanceSetting"),
     resolved_mode(display, "mapAppearanceMode", "mapAppearanceSetting"))
}

// BMW libNmeCarPlay constructs both updates with the same per-display parameters.
pub(crate) fn appearance(command: &Value) -> Option<(String, bool, bool)> {
    let map = match command.get("type")?.as_str()? {
        "uiAppearanceUpdate" => false, "mapAppearanceUpdate" => true, _ => return None,
    };
    let params = command.get("params")?;
    params.get("uuid")?;
    let uuid = display_target(command).ok()??;
    let dark = resolved_mode(params, "appearanceMode", "appearanceSetting")?;
    Some((uuid, map, dark))
}

fn elements(value: Option<&Value>) -> Vec<&'static str> {
    LIMITED_ELEMENTS.into_iter().filter(|name| value.and_then(Value::as_array)
        .is_some_and(|entries| entries.iter().any(|entry| entry.as_str() == Some(*name)))).collect()
}

#[derive(Clone, Copy)]
pub(crate) struct FocusOffer {
    pub token: i64,
    pub rect: [i32; 4],
    pub heading: i32,
}

struct FocusOwner {
    token: i64,
    phone: bool,
    screen_grant: u64,
    received_at: std::time::Instant,
}

pub(crate) struct FocusSession {
    display: (u32, u32),
    // The token expires on any subsequent transfer, including a second give to this phone.
    owner: parking_lot::Mutex<FocusOwner>,
}

impl FocusSession {
    pub(crate) fn new(display: (u32, u32), since: std::time::Instant) -> Self {
        Self { display, owner: parking_lot::Mutex::new(FocusOwner { token: 0, phone: false, screen_grant: 0, received_at: since }) }
    }

    pub(crate) fn update(&self, phone: bool, screen_grant: u64, at: std::time::Instant) -> bool {
        static NEXT: std::sync::atomic::AtomicI64 = std::sync::atomic::AtomicI64::new(1);
        let mut owner = self.owner.lock();
        if at < owner.received_at { return false; }
        let token = NEXT.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        *owner = FocusOwner { token, phone, screen_grant, received_at: at };
        drop(owner);
        crate::emit_receiver_ui("focusOwner", json!({"phone":phone,"token":token}));
        true
    }

    fn command(&self, offer: FocusOffer) -> Option<Value> {
        let [x,y,w,h] = offer.rect;
        if x < 0 || y < 0 || w <= 0 || h <= 0 || i64::from(x) + i64::from(w) > i64::from(self.display.0)
            || i64::from(y) + i64::from(h) > i64::from(self.display.1) || !matches!(offer.heading, 1|2|4|8|16|32) {
            return None;
        }
        let params = Value::dict(vec![("originXPixels", Value::int(x.into())), ("originYPixels", Value::int(y.into())),
            ("widthPixels", Value::int(w.into())), ("heightPixels", Value::int(h.into())),
            ("focusHeading", Value::int(offer.heading.into()))]);
        Some(Value::dict(vec![("type", Value::str("deviceOfferFocus")), ("params", params)]))
    }

    pub(crate) async fn send(&self, control: &crate::rtsp::RtspChannel, offer: FocusOffer) {
        let Some(command) = self.command(offer) else { return; };
        let check = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
            control.while_session_live(|| {
                let modes = control.bound_modes()?.lock();
                let owner = self.owner.lock();
                if !owner.phone || owner.token != offer.token || !modes.screen_owned()
                    || modes.screen_grant_generation() != owner.screen_grant { return None; }
                if let Some(areas) = control.view_areas.get() { return areas.with_focus_permission(write); }
                Some(write())
            }).flatten()
        };
        // The RTSP reply acknowledges the offer. Only accessoryAcquireFocus relinquishes local focus.
        let _ = control.command_while(&crate::bplist::encode(&command), std::time::Duration::from_secs(2),
            &check, std::future::pending()).await;
    }
}

pub(crate) struct LimitedUi {
    elements: Vec<&'static str>,
    last: Option<Instant>,
}

impl LimitedUi {
    pub(crate) fn from_info(info: &Value) -> Self {
        Self { elements: elements(info.get("limitedUIElements")), last: None }
    }

    pub(crate) fn update_at(&mut self, value: &Value, at: Instant) -> Option<Json> {
        if self.last.is_some_and(|last| at < last) { return None; }
        let value = self.update(value)?;
        self.last = Some(at);
        Some(value)
    }

    pub(crate) fn update(&mut self, value: &Value) -> Option<Json> {
        let enabled = flag(field(value, "limitedUI")?)?;
        if let Some(list) = field(value, "limitedUIElements") {
            list.as_array()?;
            self.elements = elements(Some(list));
        }
        Some(json!({ "limitedUI": enabled, "limitedUIElements": self.elements }))
    }
}

pub(crate) fn destination(command: &Value) -> Option<&'static str> {
    let (scheme, _) = field(command, "url")?.as_str()?.split_once(':')?;
    ["maps:", "music:", "nowplaying:", "mobilephone:"].into_iter()
        .find(|target| scheme.eq_ignore_ascii_case(target.trim_end_matches(':')))
}

pub(crate) fn info_context_summary(info: &Value, include_missing: bool) -> Option<String> {
    fn summarize(value: Option<&Value>) -> String {
        match value {
            None => "absent".into(),
            Some(Value::Array(urls)) => {
                let schemes = urls.iter().take(8).map(|url| {
                    let Some((scheme, _)) = url.as_str().and_then(|url| url.split_once(':')) else {
                        return "invalid";
                    };
                    ["maps", "mobilephone", "nowplaying", "messages", "music"].into_iter()
                        .find(|known| scheme.eq_ignore_ascii_case(known)).unwrap_or("other")
                }).collect::<Vec<_>>();
                format!("{}:{schemes:?}", urls.len())
            }
            Some(_) => "invalid".into(),
        }
    }
    let last = info.get("uiContextLastOnDisplayURLs");
    let now = info.get("uiContextNowOnDisplayURLs");
    (include_missing || last.is_some() || now.is_some()).then(||
        format!("uiContextLastOnDisplayURLs={} uiContextNowOnDisplayURLs={}", summarize(last), summarize(now)))
}

pub(crate) fn focus(command: &Value, display: (u32,u32)) -> Option<Json> {
    let number = |key| field(command, key).and_then(Value::as_int);
    let (dw, dh) = (i64::from(display.0), i64::from(display.1));
    let (x, y) = (number("originXPixels")?, number("originYPixels")?);
    let (w, h) = (number("widthPixels")?, number("heightPixels")?);
    if x < 0 || y < 0 || w <= 0 || h <= 0 || x.checked_add(w)? > dw || y.checked_add(h)? > dh {
        return None;
    }
    let heading = number("focusHeading")?;
    if !matches!(heading, 1 | 2 | 4 | 8 | 16 | 32) { return None; }
    Some(json!({ "originXPixels": x, "originYPixels": y, "widthPixels": w, "heightPixels": h,
        "focusHeading": heading, "displayWidth": dw, "displayHeight": dh }))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn info_context_diagnostics_distinguish_missing_and_malformed_values_without_logging_urls() {
        let info = Value::dict(vec![
            ("uiContextLastOnDisplayURLs", Value::array(vec![
                Value::str("MAPS:/private/address?token=private"), Value::str("private-scheme:/destination"),
                Value::int(5),
            ])),
            ("uiContextNowOnDisplayURLs", Value::str("not-an-array")),
        ]);
        let summary = info_context_summary(&info, false).unwrap();
        assert!(summary.contains("3:[\"maps\", \"other\", \"invalid\"]"));
        assert!(summary.contains("uiContextNowOnDisplayURLs=invalid"));
        assert!(!summary.contains("private"));
        let empty = Value::dict(vec![]);
        assert!(info_context_summary(&empty, false).is_none());
        assert!(info_context_summary(&empty, true).unwrap().contains("uiContextNowOnDisplayURLs=absent"));
    }

    #[tokio::test]
    async fn focus_offer_uses_main_coordinates_and_waits_for_separate_acquisition() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        use tokio::net::{TcpListener, TcpStream};
        use std::time::{Duration, Instant};
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let phone = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer, _) = listener.accept().await.unwrap();
        let (read, write) = phone.into_split();
        let (control, _inbound) = crate::rtsp::RtspChannel::spawn(read, write, None);
        let modes = crate::modes::Modes::from_info(&Value::dict(vec![]), true, false);
        let grant = modes.screen_grant_generation();
        control.bind_modes(std::sync::Arc::new(parking_lot::Mutex::new(modes)));
        let start = Instant::now();
        let focus = FocusSession::new((800,480), start);
        assert!(focus.update(true, grant, start));
        let token = focus.owner.lock().token;
        let offer = FocusOffer { token, rect: [12,24,64,32], heading: 4 };
        assert!(focus.command(FocusOffer { rect:[795,0,10,1], ..offer }).is_none());
        let peer_task = tokio::spawn(async move {
            let mut wire = Vec::new();
            let request = loop {
                let mut chunk = [0;512];
                let n = peer.read(&mut chunk).await.unwrap();
                assert!(n > 0);
                wire.extend_from_slice(&chunk[..n]);
                if let Some(message) = crate::rtsp::parse_rtsp_messages(&mut wire).unwrap().pop() { break message; }
            };
            assert!(request.first_line.starts_with("POST /command "));
            let value = crate::bplist::parse(&request.body).unwrap();
            assert_eq!(value.get("type").and_then(Value::as_str), Some("deviceOfferFocus"));
            let params = value.get("params").unwrap();
            for (key, value) in [("originXPixels",12),("originYPixels",24),("widthPixels",64),
                ("heightPixels",32),("focusHeading",4)] {
                assert_eq!(params.get(key).and_then(Value::as_int), Some(value));
            }
            assert!(params.get("uuid").is_none());
            peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n",request.cseq().unwrap()).as_bytes()).await.unwrap();
            peer
        });
        focus.send(&control, offer).await;
        let mut peer = tokio::time::timeout(Duration::from_secs(3), peer_task).await.unwrap().unwrap();
        assert!(focus.owner.lock().phone);
        assert!(focus.update(false, grant, start + Duration::from_millis(1)));
        assert!(!focus.update(true, grant, start));
        focus.send(&control, offer).await;
        assert!(tokio::time::timeout(Duration::from_millis(60), peer.read_u8()).await.is_err());
    }

    #[test]
    fn appearance_resolves_each_display_field_and_rejects_conflicting_targets() {
        let panel = Value::dict(vec![("uiAppearanceMode", Value::int(1)), ("uiAppearanceSetting", Value::int(2)),
            ("mapAppearanceMode", Value::int(0)), ("mapAppearanceSetting", Value::int(0))]);
        assert_eq!(declared_appearance(&panel), (Some(true), Some(false)));
        let params = Value::dict(vec![("uuid", Value::str("instrument")), ("appearanceMode", Value::int(0)),
            ("appearanceSetting", Value::int(1))]);
        let command = Value::dict(vec![("type", Value::str("mapAppearanceUpdate")), ("params", params.clone())]);
        assert_eq!(appearance(&command), Some(("instrument".to_owned(), true, false)));
        let conflict = Value::dict(vec![("type", Value::str("mapAppearanceUpdate")), ("params", params),
            ("uuid", Value::str("main"))]);
        assert!(appearance(&conflict).is_none());
    }

    #[test]
    fn keyframes_default_to_main_only_when_untargeted() {
        let target = |fields| main_target(&Value::dict(fields), Some("main"));
        assert!(target(vec![]));
        assert!(target(vec![("uuid", Value::str("MAIN"))]));
        assert!(!target(vec![("params",Value::dict(vec![("uuid",Value::str("unknown"))]))]));
        assert!(!target(vec![("uuid", Value::Null)]));
        assert!(!target(vec![("uuid", Value::str("alt")), ("params", Value::dict(vec![("uuid",Value::str("main"))]))]));
    }

    #[test]
    fn initial_night_preserves_unknown_and_explicit_day() {
        assert_eq!(initial_night(&Value::dict(vec![])), None);
        for (value, expected) in [(Value::bool(true), Some(true)), (Value::int(0), Some(false)),
            (Value::int(2), None), (Value::str("unknown"), None)] {
            assert_eq!(initial_night(&Value::dict(vec![("nightMode", value)])), expected);
        }
    }

    #[test]
    fn receiver_string_commands_initial_night_only_accepts_explicit_literals() {
        for (text, expected) in [
            (" 1 ", Some(true)), ("TrUe", Some(true)), (" NIGHT ", Some(true)),
            ("0", Some(false)), (" FALSE ", Some(false)), ("day", Some(false)),
            ("2", None), ("1.0", None), ("yes", None), ("", None),
        ] {
            assert_eq!(initial_night(&Value::dict(vec![("nightMode", Value::str(text))])), expected, "{text}");
        }
        assert_eq!(flag(&Value::str("1")), None);
    }

    #[test]
    fn vehicle_initial_and_partial_updates_are_ordered_per_feature() {
        let feature = |active| Value::dict(vec![("active", Value::bool(active))]);
        let info = |fields| Value::dict(vec![("vehicleInformation", Value::dict(fields))]);
        let early = Instant::now();
        let later = early + std::time::Duration::from_millis(1);
        let mut vehicle = VehicleUpdates::default();
        let first = info(vec![("ElectronicTollCollection", feature(true)), ("other", Value::str("private"))]);
        assert_eq!(vehicle.update(&first, early), Some(json!({"ElectronicTollCollection":true})));
        let command = Value::dict(vec![("params", info(vec![("ElectronicTollCollection", feature(false))]))]);
        assert_eq!(vehicle.update(&command, later), Some(json!({"ElectronicTollCollection":false})));
        let delayed = info(vec![("ElectronicTollCollection", feature(true)), ("NavigationAidedDriving", feature(true))]);
        assert_eq!(vehicle.update(&delayed, early), Some(json!({"NavigationAidedDriving":true})));
        assert!(vehicle.update(&first, early).is_none());
        assert!(vehicle.update(&info(vec![("other", feature(true))]), later).is_none());
        assert!(vehicle_flags(&info(vec![("ElectronicTollCollection", Value::dict(vec![]))])).is_none());
    }

    #[test]
    fn limit_toggle_preserves_declaration_and_malformed_update_is_atomic() {
        let info = Value::dict(vec![("limitedUIElements", Value::array(vec![Value::str("musicLists")]))]);
        let mut ui = LimitedUi::from_info(&info);
        let command = |flag, list| {
            let mut fields = vec![("limitedUI", Value::int(flag))];
            if let Some(value) = list { fields.push(("limitedUIElements", value)); }
            Value::dict(vec![("params", Value::dict(fields))])
        };
        assert!(ui.update(&command(2, Some(Value::array(vec![])))).is_none());
        assert_eq!(ui.update(&command(1, None)).unwrap(), json!({"limitedUI":true,"limitedUIElements":["musicLists"]}));
        assert_eq!(ui.update(&command(0, None)).unwrap()["limitedUI"], false);
        let early = Instant::now();
        let later = early + std::time::Duration::from_millis(1);
        assert!(ui.update_at(&command(1, None), later).is_some());
        assert!(ui.update_at(&command(0, Some(Value::array(vec![]))), early).is_none());
        assert_eq!(ui.update_at(&command(0, None), later).unwrap()["limitedUIElements"], json!(["musicLists"]));
    }

    #[test]
    fn only_known_destinations_and_bounded_main_display_focus_are_delivered() {
        assert_eq!(destination(&Value::dict(vec![("url", Value::str("MAPS:/route?private"))])), Some("maps:"));
        assert_eq!(destination(&Value::dict(vec![("url", Value::str("intent:maps"))])), None);
        assert!(!main_target(&Value::dict(vec![("uuid", Value::str("aux"))]), Some("main")));
        let rect = |w| Value::dict(vec![("originXPixels", Value::int(8)), ("originYPixels", Value::int(4)),
            ("widthPixels", Value::int(w)), ("heightPixels", Value::int(10)), ("focusHeading", Value::int(8))]);
        assert!(focus(&rect(20), (100, 50)).is_some());
        assert!(focus(&rect(i64::MAX), (100, 50)).is_none());
    }
}
