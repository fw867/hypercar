//! AirPlay HID controls, scoped to the device, application collection and report ID.
use std::collections::{BTreeMap, BTreeSet, HashMap};
use std::sync::{Arc, atomic::{AtomicU64, Ordering}};
use crate::bplist::Value;

#[derive(Clone, Default)]
struct Globals { page: u32, size: usize, count: usize, id: u8, min: i32, max: Option<i64> }
struct Field { id: u8, offset: usize, size: usize, count: usize, variable: bool, relative: bool, controller: bool, min: i32, usages: Vec<u32> }
#[derive(Default)]
struct Capabilities {
    touch: bool, pad: bool, console: bool, wheel: bool,
    keyboard: bool, media: bool, telephone: bool,
}

impl Capabilities {
    fn observe(&mut self, app: u32, usages: &[u32]) {
        self.touch |= app == 0xd0004;
        self.pad |= app == TOUCH_PAD;
        self.console |= app == MULTI_AXIS_CONTROLLER;
        self.wheel |= usages.contains(&0x10038);
        self.keyboard |= app == 0x10006 || usages.iter().any(|u| u >> 16 == 7);
        self.media |= app >> 16 == 0xc || usages.iter().any(|u| u >> 16 == 0xc);
        self.telephone |= app >> 16 == 0xb || usages.iter().any(|u| u >> 16 == 0xb);
    }
    fn names(&self) -> String {
        [(self.touch,"touch"),(self.pad,"pad"),(self.console,"console"),(self.wheel,"wheel"),
         (self.keyboard,"keyboard"),(self.media,"consumer"),(self.telephone,"phone")]
            .into_iter().filter_map(|(yes,name)| yes.then_some(name)).collect::<Vec<_>>().join(",")
    }
}

#[derive(Default)]
struct Device {
    fields: Vec<Field>,
    has_ids: bool,
    touch_reports: BTreeSet<u8>,
    touch_fields: BTreeMap<(u8, usize), TouchFields>,
    touch_pads: BTreeMap<u8, TouchPad>,
    report_bits: HashMap<u8, usize>,
    call_control_reports: BTreeMap<u8, CallControlReport>,
    pressed: HashMap<u8, BTreeSet<u32>>,
}

#[derive(Default)]
struct CallControlReport {
    telephony: bool,
    console: bool,
    other_input: bool,
    input_items: usize,
}

#[derive(Clone, Copy)]
struct TouchField { offset: usize, size: usize, min: i64, max: Option<i64> }

impl TouchField {
    fn read(self, bytes: &[u8]) -> i64 {
        let value = read_bits(bytes, self.offset, self.size);
        if self.min >= 0 { return i64::from(value); }
        let shift = 32 - self.size;
        i64::from(((value << shift) as i32) >> shift)
    }

    fn pixel(self, bytes: &[u8], extent: u32, max: i64) -> u32 {
        let value = self.read(bytes).clamp(self.min, max) - self.min;
        let range = max - self.min;
        let last_pixel = extent.saturating_sub(1);
        if self.min == 0 && range == i64::from(extent) { return (value as u32).min(last_pixel); }
        ((value as u64 * u64::from(last_pixel) + (range as u64 / 2)) / range as u64) as u32
    }
}

#[derive(Default)]
struct TouchFields {
    tip: Option<TouchField>,
    touch: Option<TouchField>,
    identifier: Option<TouchField>,
    transducer: Option<TouchField>,
    ambiguous_identifier: bool,
    x: Option<TouchField>,
    y: Option<TouchField>,
    ambiguous: bool,
}

impl TouchFields {
    fn set(&mut self, usage: u32, field: TouchField) {
        let slot = match usage {
            0xd0042 => &mut self.tip,
            0xd0033 => &mut self.touch,
            0xd0038 | 0xd0051 => {
                let id = if usage == 0xd0051 { &mut self.identifier } else { &mut self.transducer };
                self.ambiguous_identifier |= id.replace(field).is_some();
                return;
            }
            0x10030 => &mut self.x,
            0x10031 => &mut self.y,
            _ => return,
        };
        self.ambiguous |= slot.replace(field).is_some();
    }

    fn sample(&self, bytes: &[u8], display: (u32, u32)) -> Option<TouchSample> {
        let (tip, x, y) = (self.tip.or(self.touch)?, self.x?, self.y?);
        let (max_x, max_y) = (x.max?, y.max?);
        if self.ambiguous || max_x <= x.min || max_y <= y.min { return None; }
        Some(TouchSample { pressed: tip.read(bytes) != 0, x: x.pixel(bytes, display.0, max_x), y: y.pixel(bytes, display.1, max_y) })
    }
}

// A Touch Pad uses its own coordinate system. Only accept an unambiguous
// absolute contact and measure motion relative to the declared axis ranges.
#[derive(Default)]
struct TouchPad {
    fields: TouchFields,
    grant: (u64, u64),
    origin: Option<(i64, i64)>,
    dispatched: bool,
}

impl TouchPad {
    fn contact(&self, body: &[u8]) -> Option<(bool, i64, i64)> {
        if self.fields.ambiguous { return None; }
        let down = self.fields.tip.or(self.fields.touch)?.read(body);
        if !matches!(down, 0 | 1) { return None; }
        let axis = |field: TouchField| {
            let max = field.max?;
            let v = field.read(body);
            if max <= field.min || !(field.min..=max).contains(&v) { return None; }
            // Normalize to the MBUX pad's 0..340 range, independent of video geometry.
            Some((v - field.min) * 340 / (max - field.min))
        };
        Some((down == 1, axis(self.fields.x?)?, axis(self.fields.y?)?))
    }

    fn swipe(&mut self, body: Option<&[u8]>, grant: (u64, u64)) -> Option<u32> {
        if self.grant != grant {
            self.origin = None;
            self.grant = grant;
        }
        let Some((down, x, y)) = body.and_then(|b| self.contact(b)) else {
            self.origin = None;
            return None;
        };
        let Some((x0, y0)) = self.origin else {
            self.origin = down.then_some((x, y));
            self.dispatched = false;
            return None;
        };
        // Some receivers only send the origin and the final position on lift.
        if !down { self.origin = None; }
        let (dx, dy) = (x - x0, y - y0);
        if self.dispatched || dx.abs().max(dy.abs()) < 40 { return None; }
        self.dispatched = true;
        Some(if dx.abs() > dy.abs() {
            if dx < 0 { CONSOLE_LEFT } else { CONSOLE_RIGHT }
        } else if dy < 0 { CONSOLE_UP } else { CONSOLE_DOWN })
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct TouchSample { pub pressed: bool, pub x: u32, pub y: u32 }

#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord)]
pub(crate) enum TouchIdentity { Identifier(u32), Slot(usize) }

pub(crate) struct MultiTouchReport {
    pub source: (String, u8),
    pub contacts: Vec<(TouchIdentity, TouchSample)>,
}

impl TouchSample {
    // Legacy receivers report pixels as either a single five-byte contact or six bytes per finger.
    pub(crate) fn legacy(report: &[u8]) -> Option<Self> {
        if report.len() < 5 { return None; }
        let contact = if report.len() % 6 == 0 {
            let finger = report.chunks_exact(6).find(|f| f[1] & 1 != 0).unwrap_or(&report[..6]);
            &finger[1..]
        } else { report };
        Some(Self {
            pressed: contact[0] & 1 != 0,
            x: u32::from(u16::from_le_bytes([contact[1], contact[2]])),
            y: u32::from(u16::from_le_bytes([contact[3], contact[4]])),
        })
    }
}

pub const CONSOLE_BACK: u32 = 0x30001;
pub const CONSOLE_SELECT: u32 = 0x30002;
pub const CONSOLE_LEFT: u32 = 0x30003;
pub const CONSOLE_RIGHT: u32 = 0x30004;
pub const CONSOLE_UP: u32 = 0x30005;
pub const CONSOLE_DOWN: u32 = 0x30006;
pub const CONSOLE_PREV: u32 = 0x30007;
pub const CONSOLE_NEXT: u32 = 0x30008;

// Keep the Telephony page: its digit usages overlap Consumer media keys.
pub const PHONE_HOOK: u32 = 0x000b_0020;
pub const PHONE_DROP: u32 = 0x000b_0026;
pub fn is_phone_key(key: u32) -> bool { matches!(key, PHONE_HOOK | PHONE_DROP) }

/// CarWith-only phone control routes (e.g. AirPlay requestUI("mobilephone:") or iAP2
/// AcceptCall/EndCall fallback when Android InCallService is unavailable). Never reaches local call control.
pub const CARWITH_PHONE_HOOK: u32 = 0x0005_0020;
pub const CARWITH_PHONE_DROP: u32 = 0x0005_0026;
pub fn carwith_phone_key(key: u32) -> Option<u32> {
    match key {
        CARWITH_PHONE_HOOK => Some(PHONE_HOOK),
        CARWITH_PHONE_DROP => Some(PHONE_DROP),
        _ => None,
    }
}

/// Consumer Pause (0xB1) from a parsed HID descriptor on a receiver that never
/// declares Play/Pause Toggle (0xCD). Android may treat it as Play only when
/// the selected player is already paused and advertises ACTION_PLAY.
pub const PAUSE_NO_TOGGLE: u32 = 0x0004_00b1;

const MULTI_AXIS_CONTROLLER: u32 = 0x0001_0008;
const TOUCH_PAD: u32 = 0x000d_0005;
const MAX_ROTATION_STEPS: usize = 16;

fn supported(u: u32) -> bool { matches!(u, 0xb0|0xb1|0xb3|0xb4|0xb5|0xb6|0xb7|0xb9|0xcd|0xcf) }

#[cfg(test)]
#[test]
fn scan_hold_aggregates_devices_and_emits_release_only_after_last_source() {
    let mut hid = ConsumerHid::default();
    let first = Value::int(1);
    let second = Value::int(2);
    assert_eq!(hid.report(Some(&first), &[0xb3]), Some(vec![0xb3]));
    assert_eq!(hid.report(Some(&first), &[0xb3]), Some(vec![]));
    assert_eq!(hid.report(Some(&second), &[0xb3]), Some(vec![]));
    assert_eq!(hid.report(Some(&first), &[0]), Some(vec![]));
    assert_eq!(hid.report(Some(&second), &[0]), Some(vec![0x100b3]));
    assert_eq!(hid.report(Some(&first), &[0xb4]), Some(vec![0xb4]));
    assert_eq!(hid.report(Some(&first), &[0xb5]), Some(vec![0xb5, 0x100b4]));
}
pub(crate) const MAX_HID_DEVICES: usize = 32;

pub(crate) fn device_lists(info: &Value) -> impl Iterator<Item = &[Value]> {
    ["hidDevices", "hids", "hid"].into_iter()
        .filter_map(move |key| info.get(key)?.as_array())
        .map(|devices| &devices[..devices.len().min(MAX_HID_DEVICES)])
}

pub(crate) fn display_bindings(entry: &Value) -> impl Iterator<Item = &Value> {
    entry.as_dict().into_iter().flatten()
        .filter_map(|(key, value)| (key.as_str() == Some("displayUUID")).then_some(value))
}

pub(crate) fn identity(v: &Value) -> Option<String> {
    v.as_str().map(|s| s.trim().to_ascii_lowercase().trim_start_matches("0x").to_string())
        .or_else(|| v.as_int().filter(|n| *n>=0).map(|n| format!("{n:x}")))
}

fn display_identity(id: &str) -> String {
    let id = id.trim();
    uuid::Uuid::parse_str(id).map_or_else(|_| id.to_ascii_lowercase(), |uuid| uuid.simple().to_string())
}

#[cfg(test)]
mod tests {
    use super::*;
    // Apple's R14G17 HIDTelephony.c: array indices, including a final keyboard usage.
    const TELEPHONY: &[u8] = &[
        0x05,0x0b,0x09,7,0xa1,1,0x15,0,0x25,0x11,0x05,0x0b,
        0x09,0,0x09,0x20,0x09,0x21,0x09,0x26,0x09,0x2f,
        0x09,0xb0,0x09,0xb1,0x09,0xb2,0x09,0xb3,0x09,0xb4,
        0x09,0xb5,0x09,0xb6,0x09,0xb7,0x09,0xb8,0x09,0xb9,
        0x09,0xba,0x09,0xbb,0x05,7,0x09,0x2a,0x75,8,0x95,1,0x81,0,0xc0,
    ];

    #[test]
    fn local_phone_keys_merge_duplicate_devices_and_report_ids_until_every_release() {
        let mut descriptor = vec![0x85, 1];
        descriptor.extend(TELEPHONY);
        descriptor.extend([0x85, 2]);
        descriptor.extend(TELEPHONY);
        let a = Value::int(1); let b = Value::int(2);
        let info = Value::dict(vec![("hidDevices", Value::array([a.clone(), b.clone()].into_iter().map(|id|
            Value::dict(vec![("uuid", id), ("hidDescriptor", Value::Data(descriptor.clone()))])).collect()))]);
        let mut local = ConsumerHid::from_info(&info).with_local_phone_dedup(true);
        assert_eq!(local.report(Some(&a), &[1, 1]), Some(vec![PHONE_HOOK]));
        assert_eq!(local.report(Some(&a), &[2, 1]), Some(vec![]));
        assert_eq!(local.report(Some(&b), &[1, 1]), Some(vec![]));
        assert_eq!(local.report(Some(&a), &[1, 0]), Some(vec![]));
        assert_eq!(local.report(Some(&a), &[1, 1]), Some(vec![]));
        assert_eq!(local.report(Some(&b), &[2, 3]), Some(vec![PHONE_DROP]));
        assert_eq!(local.report(Some(&a), &[2, 3]), Some(vec![]));
        for id in [&a, &b] { for report in [1, 2] { assert_eq!(local.report(Some(id), &[report, 0]), Some(vec![])); } }
        assert_eq!(local.report(Some(&b), &[1, 1]), Some(vec![PHONE_HOOK]));
        let mut carwith = ConsumerHid::from_info(&info).with_local_phone_dedup(false);
        assert_eq!(carwith.report(Some(&a), &[1, 1]), Some(vec![PHONE_HOOK]));
        assert_eq!(carwith.report(Some(&b), &[1, 1]), Some(vec![PHONE_HOOK]));
    }

    #[test]
    fn phone_array_uses_qualified_usages_and_only_new_press_edges() {
        let id=Value::int(9);
        let info=Value::dict(vec![("hidDevices",Value::array(vec![Value::dict(vec![
            ("uuid",id.clone()),("hidDescriptor",Value::Data(TELEPHONY.to_vec())),
        ])]))]);
        let mut hid=ConsumerHid::from_info(&info);
        assert_eq!(hid.report(Some(&id),&[1]),Some(vec![0xb0020]));
        assert_eq!(hid.report(Some(&id),&[1]),Some(vec![]));
        assert_eq!(hid.report(Some(&id),&[]),Some(vec![]));
        assert_eq!(hid.report(Some(&id),&[1]),Some(vec![]),"short report must not release a held key");
        assert_eq!(hid.report(Some(&id),&[0]),Some(vec![]));
        assert_eq!(hid.report(Some(&id),&[1]),Some(vec![0xb0020]));
        assert_eq!(hid.report(Some(&id),&[3]),Some(vec![0xb0026]));
        for index in [0,2,4,5,8,10,11,17,255] {
            assert_eq!(hid.report(Some(&id),&[index]),Some(vec![]),"telephone digits/Flash/Mute/delete must not control media");
        }
        assert_eq!(hid.report(Some(&id),&[0x20]),Some(vec![]),"the report is an index, not a direct Usage");
        let mut reconnected=ConsumerHid::from_info(&info);
        assert_eq!(reconnected.report(Some(&id),&[3]),Some(vec![0xb0026]));
        assert_eq!(hid.report(Some(&Value::int(99)),&[1]),Some(vec![]));
        assert_eq!(ConsumerHid::default().report(None,&[1]),Some(vec![]));
    }

    #[test]
    fn phone_bitmap_and_report_ids_do_not_alias_media_or_other_devices() {
        let mut descriptor=vec![0x05,0x0b,0x09,7,0xa1,1,0x85,4,
            0x15,0,0x25,1,0x09,0x20,0x09,0x26,0x75,1,0x95,2,0x81,2,
            0x75,6,0x95,1,0x81,1,0xc0];
        descriptor.extend([0x05,0x0c,0x09,1,0xa1,1,0x85,5,0x15,0,0x25,1,
            0x09,0xb5,0x75,1,0x95,1,0x81,2,0x75,7,0x81,1,0xc0]);
        let a=Value::int(1);let b=Value::int(2);
        let mut hid=ConsumerHid::from_info(&Value::dict(vec![("hidDevices",Value::array(
            [a.clone(),b.clone()].into_iter().map(|id|Value::dict(vec![
                ("uuid",id),("hidDescriptor",Value::Data(descriptor.clone())),
            ])).collect(),
        ))]));
        assert_eq!(hid.report(Some(&a),&[4,3]),Some(vec![0xb0020,0xb0026]));
        assert_eq!(hid.report(Some(&a),&[5,1]),Some(vec![0xb5]));
        assert_eq!(hid.report(Some(&a),&[4,3]),Some(vec![]));
        assert_eq!(hid.report(Some(&b),&[4,1]),Some(vec![0xb0020]));
        assert_eq!(hid.report(Some(&a),&[4]),Some(vec![]));
        assert_eq!(hid.report(Some(&a),&[8,1]),Some(vec![]));
        assert_eq!(hid.report(Some(&a),&[4,0]),Some(vec![]));
        assert_eq!(hid.report(Some(&a),&[4,2]),Some(vec![0xb0026]));
        let wrong_page=[0x05,0x0c,0x09,1,0xa1,1,0x09,0x20,0x09,0x26,
            0x15,0,0x25,1,0x75,1,0x95,2,0x81,2,0xc0];
        let mut consumer=Device::parse(&wrong_page).unwrap();
        assert!(consumer.report(&[3]).is_empty(),"Consumer page 0x20/0x26 are not phone operations");
    }
    // MGU-81 /info hard keys and touchscreen, and G38 NBT Evo hard keys.
    const MGU_KNOB: &[u8] = &[
        0x05,1,0x09,8,0xa1,1,0x05,9,0x09,1,0x15,0,0x25,1,0x75,1,0x95,1,0x81,2,
        0x05,0x0c,0x75,1,0x95,1,0x81,1,0x0a,0x24,2,0x15,0,0x25,1,0x75,1,0x95,1,
        0x81,2,0x75,5,0x95,1,0x81,1,0x05,1,0x09,0x30,0x09,0x31,0x15,0x81,0x25,
        0x7f,0x75,8,0x95,2,0x81,2,0x05,1,0x09,0x38,0x15,0x81,0x25,0x7f,0x75,8,
        0x95,1,0x81,6,0xc0,
    ];
    #[test]
    fn call_diagnostics_trace_raw_hook_drop_and_console_without_dial_digits_or_touch() {
        let phone = Device::parse(TELEPHONY).unwrap();
        assert_eq!(phone.call_control_sample(&[1]), Some((0, true, Some(&[1][..]))));
        assert_eq!(phone.call_control_sample(&[3]), Some((0, true, Some(&[3][..]))));
        assert_eq!(phone.call_control_sample(&[5]), Some((0, true, None)));
        assert_eq!(phone.call_control_sample(&[1, 2]), None);
        let console = Device::parse(MGU_KNOB).unwrap();
        assert_eq!(console.call_control_sample(&[0, 0, 0, 1]), Some((0, false, Some(&[0, 0, 0, 1][..]))));
        let touch = Device::parse(&[0x05,0x0d,0x09,4,0xa1,1,0x09,0x42,0x75,1,0x95,1,0x81,2,0xc0]).unwrap();
        assert_eq!(touch.call_control_sample(&[1]), None);
    }

    const G38_KNOB: &[u8] = &[
        0x05,1,0x09,8,0xa1,1,0x05,9,0x09,1,0x15,0,0x25,1,0x75,1,0x95,1,0x81,2,
        0x05,0x0c,0x0a,0x24,2,0x95,1,0x81,2,0x95,6,0x81,1,0x05,1,0x09,0x38,
        0x15,0x81,0x25,0x7f,0x75,8,0x95,1,0x81,6,0xc0,
    ];
    const MGU_TOUCH: &[u8] = &[
        0x05,0x0d,0x09,4,0xa1,1,0x05,0x0d,0x09,0x22,0xa1,2,0x05,0x0d,0x09,0x33,
        0x15,0,0x25,1,0x75,1,0x95,1,0x81,2,0x75,7,0x95,1,0x81,1,0x05,1,0x09,
        0x30,0x15,0,0x26,0x66,0x0a,0x75,0x10,0x95,1,0x81,2,0x09,0x31,0x15,0,0x26,
        0x2c,3,0x75,0x10,0x95,1,0x81,2,0xc0,0xc0,
    ];

    // MBUX steering wheel Touch Pad. The contact payload also looks like a legacy touch screen.
    const MBUX_PAD: &[u8] = &[
        5,13,9,5,0xa1,1,5,13,9,0x22,0xa1,2,5,13,9,0x33,0x15,0,0x25,1,0x75,1,0x95,1,0x81,2,
        0x75,7,0x95,1,0x81,1,5,1,9,0x30,0x15,0,0x26,0x54,1,0x35,0,0x46,0x34,0,0x55,15,0x65,17,
        0x75,16,0x95,1,0x81,2,9,0x31,0x15,0,0x26,0x54,1,0x35,0,0x46,0x34,0,0x55,15,0x65,17,
        0x75,16,0x95,1,0x81,2,0xc0,0xc0,
    ];

    #[test]
    fn touch_pad_swipe_emits_one_dominant_console_key_and_never_a_screen_contact() {
        let pad = Value::int(1);
        let screen = Value::int(2);
        let mut descriptor = MBUX_PAD.to_vec();
        descriptor[3] = 4;
        let info = Value::dict(vec![("hidDevices", Value::array(vec![
            Value::dict(vec![("uuid", pad.clone()), ("hidDescriptor", Value::Data(MBUX_PAD.to_vec()))]),
            Value::dict(vec![("uuid", screen.clone()), ("hidDescriptor", Value::Data(descriptor))]),
        ]))]);
        let mut hid = ConsumerHid::for_session(1, &info, "main");
        let start = [1, 206, 0, 6, 1];
        let end = [0, 9, 1, 84, 1];
        assert_eq!(hid.report(Some(&pad), &end), Some(vec![]));
        assert_eq!(hid.report(Some(&pad), &start), Some(vec![]));
        assert_eq!(hid.touch_sample(Some(&pad), &start, (1920,720)), None);
        assert_eq!(hid.report(Some(&screen), &start), None);
        assert_eq!(hid.touch_sample(Some(&screen), &start, (1920,720)),
            Some(TouchSample { pressed: true, x: 1163, y: 554 }));
        assert_eq!(hid.report(Some(&pad), &end), Some(vec![CONSOLE_DOWN]));
        for (x, y, expected) in [(130, 170, CONSOLE_LEFT), (210, 165, CONSOLE_RIGHT), (166, 130, CONSOLE_UP)] {
            assert_eq!(hid.report(Some(&pad), &[1,170,0,170,0]), Some(vec![]));
            assert_eq!(hid.report(Some(&pad), &[1,131,0,180,0]), Some(vec![]));
            assert_eq!(hid.report(Some(&pad), &[1,x,0,y,0]), Some(vec![expected]));
            assert_eq!(hid.report(Some(&pad), &[1,80,0,5,0]), Some(vec![]));
            assert_eq!(hid.report(Some(&pad), &[0,80,0,5,0]), Some(vec![]));
        }
        assert_eq!(hid.report(Some(&pad), &start), Some(vec![]));
        assert_eq!(hid.report(Some(&pad), &[0,208,0,5,1]), Some(vec![]));
        assert_eq!(hid.report(Some(&pad), &start), Some(vec![]));
        let mut next = ConsumerHid::for_session(2, &info, "main");
        assert_eq!(next.report(Some(&pad), &end), Some(vec![]));
    }

    #[test]
    fn touch_pad_gestures_are_isolated_by_uuid_report_id_and_display() {
        let mut descriptor = Vec::new();
        for (id, fields) in [(1, MBUX_PAD), (2, MBUX_PAD), (3, MGU_TOUCH), (4, TELEPHONY)] {
            descriptor.extend_from_slice(&fields[..6]);
            descriptor.extend([0x85, id]);
            descriptor.extend_from_slice(&fields[6..]);
        }
        let info = Value::dict(vec![("hidDevices", Value::array((1..=3).map(|id|
            Value::dict(vec![("uuid", Value::int(id)), ("hidDescriptor", Value::Data(descriptor.clone())),
                ("displayUUID", Value::str(if id == 3 { "cluster" } else { "main" }))])
        ).collect()))]);
        let mut hid = ConsumerHid::for_session(1, &info, "main");
        let first = Value::int(1);
        let second = Value::int(2);
        let start = [1,1,170,0,170,0];
        let end = [1,0,0,0,170,0];
        for uuid in [None, Some(&Value::int(3)), Some(&Value::int(99))] {
            assert_eq!(hid.report(uuid, &start), Some(vec![]));
            assert_eq!(hid.report(uuid, &end), Some(vec![]));
            assert_eq!(hid.touch_sample(uuid, &start, (1920,720)), None);
        }
        assert_eq!(hid.report(Some(&first), &start), Some(vec![]));
        assert_eq!(hid.report(Some(&second), &end), Some(vec![]));
        assert_eq!(hid.report(Some(&first), &[2,0,0,0,170,0]), Some(vec![]));
        assert_eq!(hid.report(Some(&first), &[3,1,170,0,170,0]), None);
        assert_eq!(hid.report(Some(&first), &[4,1]), Some(vec![PHONE_HOOK]));
        assert_eq!(hid.report(Some(&first), &end), Some(vec![CONSOLE_LEFT]));
        assert_eq!(hid.report(Some(&first), &[4,1]), Some(vec![]));
        assert_eq!(hid.report(Some(&first), &[4,0]), Some(vec![]));
        assert_eq!(hid.report(Some(&first), &[4,3]), Some(vec![PHONE_DROP]));
    }

    #[test]
    fn anonymous_touch_pad_blocks_only_ambiguous_contacts_not_declared_legacy_screens() {
        let screen = Value::int(7);
        let info = Value::dict(vec![("hidDevices", Value::array(vec![
            Value::dict(vec![("hidDescriptor", Value::Data(MBUX_PAD.to_vec()))]),
            Value::dict(vec![("uuid", screen.clone())]),
        ]))]);
        let mut hid = ConsumerHid::for_session(1, &info, "main");
        let single = [1,170,0,170,0];
        let fingers = [1,1,170,0,170,0,2,0,0,0,0,0];
        let expected = Some(TouchSample { pressed: true, x: 170, y: 170 });
        assert_eq!(hid.report(None, &single), Some(vec![]));
        assert_eq!(hid.touch_sample(None, &single, (1920,720)), None);
        assert_eq!(hid.report(Some(&screen), &single), None);
        assert_eq!(hid.touch_sample(Some(&screen), &single, (1920,720)), expected);
        assert_eq!(hid.report(None, &fingers), None);
        assert_eq!(hid.touch_sample(None, &fingers, (1920,720)), expected);
    }

    #[test]
    fn touch_pad_does_not_cross_screen_grants_or_viewports_and_phone_keys_remain_independent() {
        let pad = Value::int(1);
        let phone = Value::int(2);
        let info = Value::dict(vec![("hidDevices", Value::array(vec![
            Value::dict(vec![("uuid", pad.clone()), ("hidDescriptor", Value::Data(MBUX_PAD.to_vec()))]),
            Value::dict(vec![("uuid", phone.clone()), ("hidDescriptor", Value::Data(TELEPHONY.to_vec()))]),
        ]))]);
        let mut hid = ConsumerHid::for_session(1, &info, "main");
        let start = [1,170,0,170,0];
        let end = [0,0,0,170,0];
        for next in [(2,1), (1,2)] {
            assert_eq!(hid.report_with_pad_grant(Some(&pad), &start, || Some((1,1))), Some(vec![]));
            assert_eq!(hid.report_with_pad_grant(Some(&pad), &end, || Some(next)), Some(vec![]));
            assert_eq!(hid.report_with_pad_grant(Some(&pad), &start, || Some(next)), Some(vec![]));
            assert_eq!(hid.report_with_pad_grant(Some(&pad), &end, || None), Some(vec![]));
            assert_eq!(hid.report_with_pad_grant(Some(&pad), &end, || Some(next)), Some(vec![CONSOLE_LEFT]));
        }
        assert_eq!(hid.report_with_pad_grant(Some(&phone), &[1], || panic!("phone key requires no screen grant")),
            Some(vec![PHONE_HOOK]));
    }

    #[test]
    fn touch_pad_truncated_oversize_and_out_of_range_samples_cannot_complete_a_gesture() {
        let id = Value::int(1);
        let mut hid = ConsumerHid::from_info(&Value::dict(vec![("hidDevices", Value::array(vec![
            Value::dict(vec![("uuid", id.clone()), ("hidDescriptor", Value::Data(MBUX_PAD.to_vec()))]),
        ]))]));
        for bad in [&[1,0,0,0][..], &[1,0,0,0,0,0], &[1,255,255,0,0]] {
            assert_eq!(hid.report(Some(&id), &[1,170,0,170,0]), Some(vec![]));
            assert_eq!(hid.report(Some(&id), bad), Some(vec![]));
            assert_eq!(hid.report(Some(&id), &[0,10,0,170,0]), Some(vec![]));
        }
    }
    #[test]
    fn bmw_absolute_buttons_and_axes_emit_once_until_release_or_reversal() {
        let mut d = Device::parse(MGU_KNOB).unwrap();
        assert_eq!(d.report(&[0,0,0,2]), vec![0x30008; 2]);
        assert_eq!(d.report(&[0,0,0,0xff]), vec![0x30007]);
        assert_eq!(d.report(&[1,0,0,0]), vec![0x30002]);
        assert!(d.report(&[1,0,0,0]).is_empty());
        assert_eq!(d.report(&[4,0,0,0]), vec![0x30001]);
        assert!(d.report(&[0,0,0,0]).is_empty());
        assert_eq!(d.report(&[4,0,0,0]), vec![0x30001]);
        assert_eq!(d.report(&[0,0xff,0,0]), vec![0x30003]);
        assert!(d.report(&[0,0x81,0,0]).is_empty());
        assert_eq!(d.report(&[0,0x7f,0,0]), vec![0x30004]);
        assert_eq!(d.report(&[0,0,0xff,0]), vec![0x30005]);
        assert_eq!(d.report(&[0,0,1,0]), vec![0x30006]);
    }
    #[test]
    fn bmw_relative_wheel_counts_signed_detents_on_each_report_with_a_burst_limit() {
        let mut d = Device::parse(G38_KNOB).unwrap();
        assert_eq!(d.report(&[2,0]), vec![0x30001]);
        assert_eq!(d.report(&[0,2]), vec![0x30008; 2]);
        assert_eq!(d.report(&[0,2]), vec![0x30008; 2]);
        assert_eq!(d.report(&[0,0xfd]), vec![0x30007; 3]);
        assert_eq!(d.report(&[0,0x7f]), vec![0x30008; 16]);
        assert_eq!(d.report(&[0,0x81]), vec![0x30007; 16]);
        assert!(d.report(&[0,0]).is_empty());
        assert!(d.report(&[0xb5]).is_empty());
    }
    #[test]
    fn bmw_composite_report_ids_keep_touch_media_and_console_independent() {
        let mut all = Vec::new();
        for (id, desc) in [(1, MGU_TOUCH), (2, MGU_KNOB), (3, &bitmap(false)[..])] {
            all.extend_from_slice(&desc[..6]);
            all.extend([0x85,id]);
            all.extend_from_slice(&desc[6..]);
        }
        let id = Value::int(7);
        let mut h = ConsumerHid::from_info(&Value::dict(vec![("hidDevices",Value::array(vec![
            Value::dict(vec![("uuid",id.clone()),("hidDescriptor",Value::Data(all))]),
        ]))]));
        assert_eq!(h.report(Some(&id), &[1,1,0xb5,0,0xb6,0]), None);
        assert_eq!(h.touch_sample(Some(&id), &[1,1,0xb5,0,0xb6,0], (2662,812)),
            Some(TouchSample { pressed:true, x:0xb5, y:0xb6 }));
        assert_eq!(h.report(Some(&id), &[2,4,0,0,0]), Some(vec![0x30001]));
        assert_eq!(h.report(Some(&id), &[3,4]), Some(vec![0xb5]));
        assert_eq!(h.report(Some(&id), &[2,4,0,0,0]), Some(vec![]));
        assert_eq!(h.report(Some(&id), &[8,0xb6]), Some(vec![]));
    }
    #[test]
    fn bmw_declared_touch_uuid_cannot_fall_back_to_raw_media_or_knob() {
        let touch = Value::int(0);
        let knob = Value::int(1);
        let mut h = ConsumerHid::from_info(&Value::dict(vec![("hidDevices",Value::array(vec![
            Value::dict(vec![("uuid",touch.clone()),("hidDescriptor",Value::Data(MGU_TOUCH.to_vec()))]),
            Value::dict(vec![("uuid",knob.clone()),("hidDescriptor",Value::Data(G38_KNOB.to_vec()))]),
        ]))]));
        assert_eq!(h.report(Some(&touch), &[0xb5]), None);
        assert_eq!(h.report(Some(&touch), &[1,0xb6,0,0xb5,0]), None);
        assert_eq!(h.touch_sample(Some(&touch), &[1,0xb6,0,0xb5,0], (2662,812)),
            Some(TouchSample { pressed:true, x:0xb6, y:0xb5 }));
        assert_eq!(h.report(Some(&knob), &[1,0]), Some(vec![0x30002]));
        assert_eq!(h.report(None, &[2,0]), Some(vec![]));
        assert_eq!(h.report(None, &[0xb5]), Some(vec![]));
        assert_eq!(h.report(Some(&Value::int(9)), &[0xb6]), Some(vec![]));
    }

    #[test]
    fn finger_collections_use_the_active_contacts_signed_axes_and_reject_short_reports() {
        let mut descriptor = vec![0x05,0x0d,0x09,4,0xa1,1,0x85,7];
        let finger = [
            0x05,0x0d,0x09,0x22,0xa1,2,0x09,0x42,0x15,0,0x25,1,0x75,1,0x95,1,0x81,2,
            0x75,7,0x95,1,0x81,1,0x05,1,0x09,0x30,0x09,0x31,
            0x16,0,0xff,0x26,0xff,0,0x75,16,0x95,2,0x81,2,0xc0,
        ];
        descriptor.extend(finger);
        descriptor.extend(finger);
        descriptor.push(0xc0);
        let id = Value::int(1);
        let hid = ConsumerHid::from_info(&Value::dict(vec![("hidDevices", Value::array(vec![
            Value::dict(vec![("uuid", id.clone()), ("hidDescriptor", Value::Data(descriptor))]),
        ]))]));
        let report = [7,0,0,0,0,0,1,0x80,0xff,0x80,0];
        assert_eq!(hid.touch_sample(Some(&id), &report, (200,200)), Some(TouchSample { pressed:true, x:50, y:150 }));
        assert_eq!(hid.touch_sample(Some(&id), &report[..10], (200,200)), None);
        assert_eq!(hid.touch_sample(None, &report[..10], (200,200)), None);
    }

    #[test]
    fn secondary_single_touch_is_rejected_before_legacy_fallback() {
        let touch = Value::int(1);
        let controls = Value::int(2);
        let mut hid = ConsumerHid::for_session(5, &Value::dict(vec![("hidDevices", Value::array(vec![
            Value::dict(vec![("uuid", touch.clone()), ("displayUUID", Value::str("cluster")),
                ("hidDescriptor", Value::Data(MGU_TOUCH.to_vec()))]),
            Value::dict(vec![("uuid", controls.clone()), ("displayUUID", Value::str("cluster")),
                ("hidDescriptor", Value::Data(bitmap(false)))]),
        ]))]), "main");
        let report = [1, 20, 0, 30, 0];
        let size = (2662, 812);

        assert!(hid.multi_touch_samples(Some(&touch), &report, size).is_err());
        assert_eq!(hid.touch_sample(Some(&touch), &report, size), None);
        assert_eq!(hid.report(Some(&controls), &[4]), Some(vec![0xb5]));
        assert!(matches!(hid.multi_touch_samples(Some(&controls), &[4], size), Ok(None)));

        hid.main_display = Some(display_identity("CLUSTER"));
        assert!(matches!(hid.multi_touch_samples(Some(&touch), &report, size), Ok(None)));
        assert_eq!(hid.touch_sample(Some(&touch), &report, size), Some(TouchSample { pressed: true, x: 20, y: 30 }));
    }

    #[test]
    fn legacy_touch_requires_main_affinity_when_an_auxiliary_touch_device_is_declared() {
        let aux = Value::int(1);
        let main = Value::int(2);
        let unknown = Value::int(3);
        let size = (2662, 812);
        let report = [1, 20, 0, 30, 0];
        for target in [Value::str("cluster"), Value::Data(vec![1; 16]), Value::int(7)] {
            for descriptor in [None, Some(vec![]), Some(MGU_TOUCH.to_vec())] {
                let mut aux_entry = vec![("uuid", aux.clone()), ("displayUUID", target.clone())];
                if let Some(descriptor) = descriptor { aux_entry.push(("hidDescriptor", Value::Data(descriptor))); }
                let info = Value::dict(vec![("hidDevices", Value::array(vec![
                    Value::dict(aux_entry),
                    Value::dict(vec![("uuid", main.clone()), ("displayUUID", Value::str("main"))]),
                ]))]);
                let mut hid = ConsumerHid::for_session(5, &info, "main");
                for uuid in [Some(&aux), Some(&unknown), None] {
                    assert!(hid.report(uuid, &report).is_none());
                    assert_eq!(hid.touch_sample(uuid, &report, size), None);
                }
                assert_eq!(hid.touch_sample(Some(&main), &report, size),
                    Some(TouchSample { pressed: true, x: 20, y: 30 }));
            }
        }
    }

    #[test]
    fn a_legacy_hid_can_target_the_main_display_in_the_canonical_uuid_encodings() {
        let id = Value::int(1);
        let report = [1, 20, 0, 30, 0];
        let size = (2662, 812);
        for (target, main) in [
            (Value::Data(vec![1; 16]), "01010101010101010101010101010101"),
            (Value::str("01010101010101010101010101010101"), "01010101-0101-0101-0101-010101010101"),
            (Value::int(7), "7"),
        ] {
            let info = Value::dict(vec![("hidDevices", Value::array(vec![
                Value::dict(vec![("uuid", id.clone()), ("displayUUID", target)]),
            ]))]);
            let hid = ConsumerHid::for_session(5, &info, main);
            assert!(hid.touch_sample(None, &report, size).is_some());
            assert!(hid.touch_sample(Some(&id), &report, size).is_some());
        }
    }

    #[test]
    fn geometry_diagnostics_keep_report_and_logical_touch_axes_distinct() {
        let descriptor = [
            0x05,0x0d,0x09,4,0xa1,1,0x85,7,0x09,0x42,0x15,0,0x25,1,0x75,8,0x95,1,0x81,2,
            0x05,1,0x09,0x30,0x15,0,0x26,0xff,0x03,0x75,16,0x81,2,
            0x09,0x31,0x15,1,0x26,0x40,0x02,0x81,2,0xc0,
        ];
        let device = Device::parse_with_outback(&descriptor, false).unwrap();
        let summary = device.diagnostic_layout();
        assert!(summary.contains("report=7") && summary.contains("x=0..1023 y=1..576"), "{summary}");
        let keys = Device::parse_with_outback(TELEPHONY, false).unwrap();
        assert!(!keys.diagnostic_layout().contains("touch_axes"));
    }

    #[test]
    fn multi_touch_uses_declared_transducer_ids_and_rejects_duplicate_active_contacts() {
        let mut descriptor = vec![0x05,0x0d,0x09,4,0xa1,1,0x85,7];
        let finger = [
            0x05,0x0d,0x09,0x22,0xa1,2,
            0x09,0x38,0x15,0,0x25,15,0x75,8,0x95,1,0x81,2,
            0x09,0x33,0x25,1,0x75,1,0x81,2,0x75,7,0x81,1,
            0x05,1,0x09,0x30,0x09,0x31,0x25,100,0x75,16,0x95,2,0x81,2,0xc0,
        ];
        descriptor.extend(finger);
        descriptor.extend(finger);
        descriptor.push(0xc0);
        let id = Value::int(1);
        let hid = ConsumerHid::from_info(&Value::dict(vec![("hidDevices", Value::array(vec![
            Value::dict(vec![("uuid", id.clone()), ("hidDescriptor", Value::Data(descriptor))]),
        ]))]));
        let mut report = [7,9,1,20,0,30,0,4,1,80,0,60,0];
        let samples = hid.multi_touch_samples(Some(&id), &report, (100,100)).unwrap().unwrap();
        assert_eq!(samples.contacts, vec![
            (TouchIdentity::Identifier(9), TouchSample { pressed:true, x:20, y:30 }),
            (TouchIdentity::Identifier(4), TouchSample { pressed:true, x:80, y:60 }),
        ]);
        assert!(hid.multi_touch_samples(Some(&id), &report[..12], (100,100)).is_err());
        report[7] = 9;
        assert!(hid.multi_touch_samples(Some(&id), &report, (100,100)).is_err());
        report[8] = 0;
        assert_eq!(hid.multi_touch_samples(Some(&id), &report, (100,100)).unwrap().unwrap().contacts.len(), 1);
    }
    #[test]
    fn ambiguous_and_unknown_devices_cannot_inject_media_or_touch_from_a_control_report() {
        let mut desc = MGU_KNOB.to_vec();
        desc.splice(6..6, [0x85,7]);
        let mut h = ConsumerHid::from_info(&Value::dict(vec![("hidDevices",Value::array(vec![
            Value::dict(vec![("uuid",Value::int(1)),("hidDescriptor",Value::Data(desc))]),
            Value::dict(vec![("uuid",Value::int(2))]),
        ]))]));
        let unknown = Value::int(3);
        for uuid in [None, Some(&unknown)] {
            assert_eq!(h.report(uuid, &[0xb5]), Some(vec![]));
            assert_eq!(h.report(uuid, &[7,1,0,0,0]), Some(vec![]));
        }
        assert_eq!(h.report(Some(&Value::int(2)), &[1,1,0,2,0]), None);
        assert_eq!(h.report(Some(&Value::int(1)), &[7,1,0,0,0]), Some(vec![0x30002]));
    }
    #[test]
    fn one_declared_long_control_layout_can_resolve_a_missing_uuid() {
        let mut desc = MGU_KNOB.to_vec();
        desc.splice(desc.len()-1..desc.len()-1, [0x75,8,0x95,2,0x81,1]);
        let mut h = ConsumerHid::from_info(&Value::dict(vec![("hidDevices",Value::array(vec![
            Value::dict(vec![("uuid",Value::int(1)),("hidDescriptor",Value::Data(desc))]),
        ]))]));
        assert_eq!(h.report(None, &[1,0,0,0,0,0]), Some(vec![0x30002]));
    }
    #[test] fn voice_hid_has_down_and_up_edges_and_does_not_repeat() {
        let mut h=ConsumerHid::default();
        assert_eq!(h.report(None,&[0xcf]),Some(vec![0xcf]));
        assert_eq!(h.report(None,&[0xcf]),Some(vec![]));
        assert_eq!(h.report(None,&[0]),Some(vec![crate::voice_key::HID_UP]));
        assert_eq!(h.report(None,&[0]),Some(vec![]));
        let descriptor=[0x05,0x0c,0x09,1,0xa1,1,0x75,1,0x95,1,0x09,0xcf,0x81,2,0xc0];
        let mut d=Device::parse(&descriptor).unwrap();
        assert_eq!(d.report(&[1]),vec![0xcf]);
        assert_eq!(d.report(&[0]),vec![crate::voice_key::HID_UP]);
    }
    fn bitmap(id:bool)->Vec<u8> {
        let mut d=vec![0x05,0x0c,0x09,0x01,0xa1,0x01];
        if id {d.extend([0x85,7]);}
        d.extend([0x15,0,0x25,1,0x75,1,0x95,5,0x09,0xb0,0x09,0xb1,0x09,0xb5,0x09,0xb6,0x09,0xb9,0x81,2,0x75,3,0x95,1,0x81,3,0xc0]);d
    }
    fn array()->Vec<u8>{vec![0x05,0x0c,0x09,1,0xa1,1,0x15,0,0x25,3,0x09,0,0x09,0xb5,0x09,0xb6,0x09,0xcd,0x75,8,0x95,1,0x81,0,0xc0]}
    fn registry()->ConsumerHid {
        ConsumerHid::from_info(&Value::dict(vec![("hidDevices",Value::array(vec![
            Value::dict(vec![("uuid",Value::int(0)),("hidDescriptor",Value::Data(bitmap(false)))]),
            Value::dict(vec![("uuid",Value::int(1)),("hidDescriptor",Value::Data(array()))]),
        ]))]))
    }
    #[test] fn session_summary_counts_track_edges_separately_from_reports() {
        let mut h = registry();
        let mut diagnostic = h.observe_track_hid();
        let device = Value::int(0);
        h.report(Some(&device), &[4]);
        h.report(Some(&device), &[4]);
        h.report(Some(&Value::int(99)), &[8]);
        let summary = h.diagnostic_summary();
        assert!(summary.contains("uuid=0 track_descriptor=both reports=2 next=1 previous=0"));
        assert!(summary.contains("uuid=1 track_descriptor=both reports=0 next=0 previous=0"));
        assert!(summary.contains("unmatched_reports=1"));
        diagnostic.sample(false, Some(0));
        assert_eq!(serde_json::to_value(&diagnostic).unwrap()["ready_generation"], 0);
        assert_eq!((diagnostic.descriptor, diagnostic.next, diagnostic.previous), ("both", 1, 0));
        assert!(registry().diagnostic_summary().contains("uuid=0 track_descriptor=both reports=0 next=0 previous=0"));
    }
    #[test] fn session_summary_keeps_bmw_knob_and_touch_separate_from_track_keys() {
        let mut hid = ConsumerHid::from_info(&Value::dict(vec![("hidDevices", Value::array(vec![
            Value::dict(vec![("uuid", Value::int(0)), ("hidDescriptor", Value::Data(MGU_KNOB.to_vec()))]),
            Value::dict(vec![("uuid", Value::int(1)), ("hidDescriptor", Value::Data(MGU_TOUCH.to_vec()))]),
        ]))]));
        let mut diagnostic = hid.observe_track_hid();
        assert_eq!(hid.report(Some(&Value::int(0)), &[0, 0, 0, 2]), Some(vec![CONSOLE_NEXT; 2]));
        assert_eq!(hid.report(Some(&Value::int(1)), &[1, 0, 0, 0, 0]), None);
        diagnostic.sample(true, None);
        assert_eq!((diagnostic.descriptor, diagnostic.next, diagnostic.previous), ("none", 0, 0));
        assert!(diagnostic.silent_peer);
        let summary = hid.diagnostic_summary();
        assert!(summary.contains("uuid=0 track_descriptor=none reports=1 next=0 previous=0"));
        assert!(summary.contains("uuid=1 track_descriptor=none reports=1 next=0 previous=0"));
        // Raw coordinate and wheel bytes can equal Consumer usages without
        // representing either a Next or a Previous press.
        for value in [0xb5, 0xb6] {
            let wheel = hid.report(Some(&Value::int(0)), &[0, 0, 0, value]).unwrap();
            assert!(!wheel.is_empty() && wheel.iter().all(|key| *key == CONSOLE_PREV));
            assert_eq!(hid.report(Some(&Value::int(1)), &[1, value, 0, value, 0]), None);
            assert_eq!(hid.report(Some(&Value::int(1)), &[value]), None);
            assert_eq!(hid.report(None, &[value]), Some(vec![]));
        }
        diagnostic.sample(false, Some(1));
        assert_eq!((diagnostic.next, diagnostic.previous), (0, 0));
    }
    #[test] fn bitmap_padding_and_array_indices_are_different() {
        let mut b=Device::parse(&bitmap(false)).unwrap();
        assert_eq!(b.report(&[4]),vec![0xb5]);
        assert!(b.report(&[4]).is_empty());
        assert!(b.report(&[0]).is_empty());
        assert_eq!(b.report(&[8]),vec![0xb6]);
        let mut a=Device::parse(&array()).unwrap();
        assert_eq!(a.report(&[1]),vec![0xb5]);
        assert_eq!(a.report(&[2]),vec![0xb6]);
        assert!(a.report(&[4]).is_empty());
    }
    #[test] fn report_ids_and_offsets_do_not_turn_padding_into_keys() {
        let mut d=bitmap(true);
        // Insert an eight-bit constant prefix before the real Consumer field.
        d.splice(8..8,[0x75,8,0x95,1,0x81,3]);
        let mut device=Device::parse(&d).unwrap();
        assert!(device.report(&[6,0xff,4]).is_empty());
        assert_eq!(device.report(&[7,0xff,4]),vec![0xb5]);
        assert!(device.report(&[7]).is_empty());
        assert!(device.report(&[7,0xff,0]).is_empty());
        assert_eq!(device.report(&[7,0,4]),vec![0xb5]);
    }
    #[test] fn device_uuid_isolates_press_state_and_touch_is_preserved() {
        let mut h=registry();let zero=Value::str("0");let one=Value::int(1);
        assert_eq!(h.report(Some(&zero),&[4]),Some(vec![0xb5]));
        assert_eq!(h.report(Some(&one),&[1]),Some(vec![0xb5]));
        assert_eq!(h.report(Some(&zero),&[4]),Some(vec![]));
        assert!(h.report(Some(&Value::str("touch")),&[1,10,0,20,0]).is_none());
        assert_eq!(h.report(Some(&one),&[0]),Some(vec![]));
        assert_eq!(h.report(Some(&zero),&[4]),Some(vec![]));
        assert_eq!(h.report(Some(&one),&[1]),Some(vec![0xb5]));
    }
    #[test] fn diagnostics_expose_offsets_and_short_report_without_coordinates() {
        let d=Device::parse(&bitmap(true)).unwrap();
        let layout=d.diagnostic_layout();
        assert!(layout.contains("id=7 offset=0 size=1 count=5"));
        assert!(layout.contains("c00b5"));
        assert!(d.diagnostic_report(&[7]).contains("short=true"));
        assert!(d.diagnostic_report(&[7,4]).contains("short=false"));
        assert!(d.diagnostic_report(&[6,4]).contains("fields=0"));
    }
    #[test] fn diagnostic_sampling_does_not_change_key_edges_or_exceed_budgets() {
        let mut h=registry();
        for _ in 0..100 {
            assert_eq!(h.report(Some(&Value::int(0)),&[4]),Some(vec![0xb5]));
            assert_eq!(h.report(Some(&Value::int(0)),&[0]),Some(vec![]));
            assert!(h.report(Some(&Value::str("touch")),&[1,10,0,20,0]).is_none());
        }
        assert_eq!(h.short_logs,64);
        assert_eq!(h.long_logs,8);
    }
    #[test] fn direct_usage_fallback_deduplicates_but_never_guesses_04() {
        let mut h=ConsumerHid::default();
        assert_eq!(h.report(None,&[0xb5]),Some(vec![0xb5]));
        assert_eq!(h.report(None,&[0xb5]),Some(vec![]));
        assert_eq!(h.report(None,&[0]),Some(vec![]));
        assert_eq!(h.report(None,&[0xb5,0]),Some(vec![0xb5]));
        assert_eq!(h.report(None,&[4]),Some(vec![]));
    }
    #[test] fn bmw_track_samples_include_direct_usages_and_never_follow_a_replaced_session() {
        let mut old = ConsumerHid::default();
        let mut first = old.observe_track_hid();
        let mut current = registry();
        let mut live = current.observe_track_hid();
        assert_eq!(old.report(None, &[0xb6]), Some(vec![0xb6]));
        first.sample(true, None);
        live.sample(false, Some(0));
        assert_eq!((first.descriptor, first.previous), ("unknown", 1));
        assert_eq!((live.next, live.previous), (0, 0));
        let mut pipeline = crate::pipeline::Pipeline::new();
        assert!(serde_json::to_value(&pipeline).unwrap().get("bmw_track_hid").is_none());
        pipeline.bmw_track_hid = Some(first);
        let json = serde_json::to_value(&pipeline).unwrap();
        assert_eq!(json["bmw_track_hid"], serde_json::json!({
            "descriptor": "unknown", "next": 0, "previous": 1, "silent_peer": true
        }));
    }
    #[test] fn usage_ranges_and_logical_minimum_are_respected() {
        let descriptor=[0x05,0x0c,0x09,1,0xa1,1,0x15,1,0x25,2,0x19,0xb5,0x29,0xb6,0x75,8,0x95,1,0x81,0,0xc0];
        let mut d=Device::parse(&descriptor).unwrap();
        assert_eq!(d.report(&[1]),vec![0xb5]);assert_eq!(d.report(&[2]),vec![0xb6]);
    }
    #[test] fn malformed_descriptors_and_short_reports_do_not_panic_or_press_keys() {
        let b=bitmap(false);
        for len in 0..b.len() {let _=Device::parse(&b[..len]);}
        assert!(Device::parse(&[0x75,0xff,0x95,0xff,0x81,2]).is_none());
        assert!(Device::parse(&[0xfe,10]).is_none());
        assert!(Device::parse(&b).unwrap().report(&[]).is_empty());
    }
    #[test] fn pause_without_toggle_descriptor_marks_fallback_only_when_no_device_declares_cd() {
        let id = Value::int(0x150c);
        // BMW ID9 style descriptor: declares 0xB0/0xB1/0xB5/0xB6, never 0xCD.
        let mut no_toggle = ConsumerHid::from_info(&Value::dict(vec![("hidDevices", Value::array(vec![
            Value::dict(vec![("uuid", id.clone()), ("hidDescriptor", Value::Data(bitmap(false)))]),
        ]))]));
        assert_eq!(no_toggle.report(Some(&id), &[2]), Some(vec![PAUSE_NO_TOGGLE]));
        assert_eq!(no_toggle.report(Some(&id), &[0]), Some(vec![]));
        assert_eq!(no_toggle.report(Some(&id), &[1]), Some(vec![0xb0]));
        assert_eq!(no_toggle.report(Some(&id), &[0]), Some(vec![]));
        assert_eq!(no_toggle.report(Some(&id), &[4]), Some(vec![0xb5]));
        // If any registered device declares 0xCD, 0xB1 stays discrete Pause.
        let mut with_toggle = registry();
        assert_eq!(with_toggle.report(Some(&Value::int(0)), &[2]), Some(vec![0xb1]));
        // Raw direct fallback without descriptors also keeps 0xB1 discrete.
        let mut raw = ConsumerHid::default();
        assert_eq!(raw.report(None, &[0xb1]), Some(vec![0xb1]));
    }
}
fn qualified(v: u32, page: u32) -> u32 { if v>0xffff { v } else { (page<<16)|v } }

fn read_bits(bytes: &[u8], offset: usize, size: usize) -> u32 {
    (0..size).fold(0, |value, i| {
        let bit = offset + i;
        value | (u32::from((bytes[bit / 8] >> (bit % 8)) & 1) << i)
    })
}

#[test]
fn input_caps_never_enable_unsupported_keyboards_or_constant_wheels() {
    let bytes = [5,1,9,6,0xa1,1,0x75,8,0x95,1,9,0x38,0x81,1,5,7,9,4,0x81,2,0xc0];
    let mut caps = Capabilities::default();
    assert!(!Device::parse_caps(&bytes,false,&mut caps).unwrap().usable());
    assert_eq!(caps.names(),"keyboard");
    assert!(Device::parse(&bytes).is_none());
    assert!(Device::parse_caps(&bytes[..bytes.len()-1],false,&mut caps).is_none());
    let mut pad = Capabilities::default();
    pad.observe(TOUCH_PAD, &[0x10038]);
    assert_eq!(pad.names(),"pad,wheel");
}

impl Device {
    #[cfg(test)]
    fn parse(bytes: &[u8]) -> Option<Self> {
        Self::parse_with_outback(bytes, false)
    }

    #[cfg(test)]
    fn parse_with_outback(bytes: &[u8], outback: bool) -> Option<Self> {
        Self::parse_caps(bytes, outback, &mut Capabilities::default()).filter(Self::usable)
    }

    fn parse_caps(bytes: &[u8], outback: bool, caps: &mut Capabilities) -> Option<Self> {
        if bytes.len()>4096 { return None; }
        let (mut at, mut g, mut stack) = (0, Globals::default(), Vec::new());
        let (mut usages, mut range) = (Vec::new(), None);
        let mut device = Self::default();
        let (mut application, mut finger, mut next_finger) = (0, 0, 0);
        let mut collections = Vec::new();
        while at<bytes.len() {
            let prefix=bytes[at]; at+=1;
            if prefix==0xfe { let len=*bytes.get(at)? as usize; at=at.checked_add(2+len)?; if at>bytes.len(){return None;} continue; }
            let size=match prefix&3 {3=>4,n=>n as usize};
            let data=bytes.get(at..at+size)?; at+=size;
            let value=data.iter().enumerate().fold(0u32,|v,(i,b)|v|((*b as u32)<<(8*i)));
            let signed = || match size { 1 => value as i8 as i32, 2 => value as i16 as i32, _ => value as i32 };
            match ((prefix>>2)&3, prefix>>4) {
                (1,0)=>g.page=value,
                (1,1)=>g.min=signed(),
                (1,2)=>g.max=Some(if g.min<0 { i64::from(signed()) } else { i64::from(value) }),
                (1,7)=>g.size=value as usize,
                (1,8)=>{if value==0||value>255{return None;} g.id=value as u8;device.has_ids=true;},
                (1,9)=>g.count=value as usize,
                (1,10)=>{if stack.len()>16{return None;}stack.push(g.clone());},
                (1,11)=>g=stack.pop()?,
                (2,0)=>usages.push(qualified(value,g.page)),
                (2,1)=>range=Some(qualified(value,g.page)),
                (2,2)=>{
                    let start=range.take()?; let end=qualified(value,g.page);
                    if end<start || end-start>512{return None;} usages.extend(start..=end);
                },
                (0,10)=>{
                    collections.push((application, finger));
                    if value == 1 { application = usages.first().copied().unwrap_or(0); finger = 0; }
                    if usages.first() == Some(&0xd0022) { next_finger += 1; finger = next_finger; }
                    usages.clear();range=None;
                },
                (0,12)=>{
                    (application, finger) = collections.pop()?;
                    usages.clear();range=None;
                },
                (0,8)=>{
                    if g.size==0||g.size>32||g.count>256{return None;}
                    let offset=*device.report_bits.get(&g.id).unwrap_or(&0);
                    let end=offset.checked_add(g.size.checked_mul(g.count)?)?;
                    if end>32768{return None;} device.report_bits.insert(g.id,end);
                    let controller = application == MULTI_AXIS_CONTROLLER;
                    if value & 1 == 0 {
                        if g.count > 0 { caps.observe(application, &usages); }
                        let report = device.call_control_reports.entry(g.id).or_default();
                        report.input_items += 1;
                        report.telephony |= application >> 16 == 0x0b || usages.iter().any(|usage| usage >> 16 == 0x0b);
                        report.console |= controller;
                        report.other_input |= usages.is_empty() || !usages.iter().all(|&usage|
                            is_phone_key(usage) || usage == 0xb0000 || usage == 0xc0224 ||
                            (usage >> 16 == 0x0c && supported(usage & 0xffff)) ||
                            (controller && (usage >> 16 == 0x09 || matches!(usage, 0x10030 | 0x10031 | 0x10038))));
                    }
                    let digitizer = application >> 16 == 0x0d;
                    if digitizer { device.touch_reports.insert(g.id); }
                    if application == TOUCH_PAD { device.touch_pads.entry(g.id).or_default(); }
                    if (matches!(application, 0xd0004 | TOUCH_PAD) || outback && (digitizer || application >> 16 == 1))
                        && value & 7 == 2 {
                        for (index, &usage) in usages.iter().take(g.count).enumerate() {
                            if matches!(usage, 0xd0042 | 0xd0033 | 0xd0038 | 0xd0051 | 0x10030 | 0x10031) {
                                let fields = if application == TOUCH_PAD {
                                    &mut device.touch_pads.entry(g.id).or_default().fields
                                } else {
                                    device.touch_fields.entry((g.id, finger)).or_default()
                                };
                                fields.set(usage, TouchField {
                                    offset: offset + index*g.size, size: g.size, min: i64::from(g.min), max: g.max,
                                });
                            }
                        }
                    }
                    if !digitizer && value&1==0 && usages.iter().any(|u|matches!(u>>16, 0x0b | 0x0c) ||
                        controller && matches!(u,0x90001|0x10030|0x10031|0x10038)) {
                        device.fields.push(Field{id:g.id,offset,size:g.size,count:g.count,
                            variable:value&2!=0,relative:value&4!=0,controller,min:g.min,usages:usages.clone()});
                    }
                    usages.clear();range=None;
                },
                (0,_)=>{usages.clear();range=None;},
                _=>{},
            }
        }
        if outback {
            device.touch_reports.extend(device.touch_fields.iter().filter_map(|(&(id, _), fields)| {
                (fields.tip.or(fields.touch).is_some() && fields.x.is_some() && fields.y.is_some()).then_some(id)
            }));
            device.touch_fields.retain(|(id, _), _| device.touch_reports.contains(id));
        }
        if !collections.is_empty() { return None; }
        Some(device)
    }

    fn usable(&self) -> bool { !self.fields.is_empty() || !self.touch_reports.is_empty() }

    fn declares_usage(&self, qualified: u32) -> bool {
        self.fields.iter().any(|field| field.usages.contains(&qualified))
    }

    fn diagnostic_layout(&self) -> String {
        let controls = self.fields.iter().take(8).map(|f| format!(
            "id={} offset={} size={} count={} variable={} relative={} min={} usages={:x?}",
            f.id,f.offset,f.size,f.count,f.variable,f.relative,f.min,
            f.usages.iter().take(24).collect::<Vec<_>>()
        ));
        let axis = |field: Option<TouchField>| field.map_or_else(|| "?".to_owned(), |field|
            format!("{}..{}", field.min, field.max.map_or_else(|| "?".into(), |n| n.to_string())));
        let axes = self.touch_fields.iter().take(8).map(|((report, slot), fields)|
            format!("touch_axes report={report} slot={slot} x={} y={}", axis(fields.x), axis(fields.y)));
        axes.chain(controls).collect::<Vec<_>>().join("; ")
    }

    fn is_touch_report(&self, bytes: &[u8]) -> bool {
        let id = if self.has_ids { bytes.first().copied() } else { Some(0) };
        id.is_some_and(|id| self.touch_reports.contains(&id))
    }

    fn matches_report_length(&self, bytes: &[u8]) -> bool {
        let (id, body) = if self.has_ids {
            let Some((&id, body)) = bytes.split_first() else { return false; };
            (id, body)
        } else {
            (0, bytes)
        };
        self.report_bits.get(&id).is_some_and(|bits| bits.div_ceil(8) == body.len())
    }

    fn call_control_sample<'a>(&self, bytes: &'a [u8]) -> Option<(u8, bool, Option<&'a [u8]>)> {
        if self.is_touch_report(bytes) || !self.matches_report_length(bytes) { return None; }
        let id = if self.has_ids { *bytes.first()? } else { 0 };
        let report = self.call_control_reports.get(&id)?;
        if !report.telephony && !report.console { return None; }
        let raw = (!report.other_input || (report.telephony && report.input_items == 1 &&
            self.is_phone_only_array_sample(id, bytes))).then_some(bytes).filter(|b| b.len() <= 32);
        Some((id, report.telephony, raw))
    }

    fn is_phone_only_array_sample(&self, id: u8, bytes: &[u8]) -> bool {
        let Some(field) = self.fields.iter().find(|f| f.id == id && !f.variable && f.count == 1) else { return false; };
        let body = if self.has_ids { &bytes[1..] } else { bytes };
        let index = i64::from(read_bits(body, field.offset, field.size)) - i64::from(field.min);
        usize::try_from(index).ok().and_then(|i| field.usages.get(i))
            .is_some_and(|&usage| is_phone_key(usage) || usage == 0xb0000)
    }

    fn diagnostic_report(&self, bytes: &[u8]) -> String {
        let (id,len)=if self.has_ids { (bytes.first().copied().unwrap_or(0),bytes.len().saturating_sub(1)) } else { (0,bytes.len()) };
        let fields:Vec<_>=self.fields.iter().filter(|f| f.id==id).collect();
        let required=self.report_bits.get(&id).copied().unwrap_or(0);
        format!("report_id={id} fields={} bits={} required_bits={required} short={}", fields.len(),len*8,len*8<required)
    }

    fn report(&mut self, bytes: &[u8]) -> Vec<u32> {
        let (id,body)=if self.has_ids {match bytes.split_first(){Some((id,b))=>(*id,b),None=>return vec![]}} else {(0,bytes)};
        let Some(&required) = self.report_bits.get(&id) else { return vec![]; };
        if required > body.len()*8 { return vec![]; }
        let mut down=BTreeSet::new();
        let mut rotation = Vec::new();
        for f in self.fields.iter().filter(|f|f.id==id) {
            for i in 0..f.count {
                let value=read_bits(body, f.offset+i*f.size, f.size);
                let usage=if f.variable {
                    if value==0 {continue;} f.usages.get(i).or_else(||f.usages.last()).copied()
                } else {
                    let index=value as i64-f.min as i64;
                    if index<0 {continue;} f.usages.get(index as usize).copied()
                };
                let Some(u) = usage else { continue; };
                if u >> 16 == 0x0c && supported(u & 0xffff) {
                    down.insert(u & 0xffff);
                } else if is_phone_key(u) {
                    down.insert(u);
                } else if u == 0xc0224 {
                    down.insert(CONSOLE_BACK);
                } else if f.controller && f.variable {
                    // BMW describes its push axes as signed, absolute and centered at zero.
                    // Wheel is a signed relative delta, including successive identical samples.
                    let shift = 32 - f.size;
                    let signed = ((value << shift) as i32) >> shift;
                    match (u, f.relative) {
                        (0x90001, false) => { down.insert(CONSOLE_SELECT); }
                        (0x10030, false) if f.min < 0 => {
                            down.insert(if signed < 0 { CONSOLE_LEFT } else { CONSOLE_RIGHT });
                        }
                        (0x10031, false) if f.min < 0 => {
                            down.insert(if signed < 0 { CONSOLE_UP } else { CONSOLE_DOWN });
                        }
                        (0x10038, true) if f.min < 0 => {
                            let count = (signed.unsigned_abs() as usize).min(MAX_ROTATION_STEPS - rotation.len());
                            let direction = if signed < 0 { CONSOLE_PREV } else { CONSOLE_NEXT };
                            rotation.resize(rotation.len() + count, direction);
                        }
                        _ => {}
                    }
                }
            }
        }
        let previous=self.pressed.entry(id).or_default();
        let mut edges:Vec<u32>=down.difference(previous).copied().collect();
        if previous.contains(&0xcf)&&!down.contains(&0xcf){edges.push(crate::voice_key::HID_UP);}
        edges.extend(rotation);
        *previous=down; edges
    }
}

#[derive(Default)]
struct ReportCounts {
    reports: u64,
    next: u64,
    previous: u64,
}

#[derive(Debug, Default)]
struct TrackPresses {
    next: AtomicU64,
    previous: AtomicU64,
}

#[derive(Clone, Debug, serde::Serialize)]
pub(crate) struct TrackHid {
    #[serde(skip)]
    presses: Arc<TrackPresses>,
    pub descriptor: &'static str,
    pub next: u64,
    pub previous: u64,
    pub silent_peer: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    ready_generation: Option<u64>,
}

impl TrackHid {
    pub(crate) fn sample(&mut self, silent_peer: bool, ready_generation: Option<u64>) {
        self.next = self.presses.next.load(Ordering::Relaxed);
        self.previous = self.presses.previous.load(Ordering::Relaxed);
        self.silent_peer = silent_peer;
        self.ready_generation = ready_generation;
    }
}

#[derive(Default)]
pub struct ConsumerHid {
    devices: HashMap<String, Device>,
    // Unattributed reports that could be from a pad must not become legacy taps.
    pad_layouts: BTreeSet<(u8, usize)>,
    advertised: BTreeSet<Option<String>>,
    display_targets: BTreeMap<Option<String>, BTreeSet<Option<String>>>,
    raw: HashMap<String, BTreeSet<u32>>,
    unknown: usize,
    short_logs: usize,
    long_logs: usize,
    session_id: Option<u64>,
    counts: BTreeMap<String, ReportCounts>,
    unmatched: ReportCounts,
    track_presses: Option<Arc<TrackPresses>>,
    main_display: Option<String>,
    call_control_trace: Option<CallControlTrace>,
    local_phone_dedup: bool,
    outback: bool,
    outback_missing_range_logs: u8,
}

#[derive(Default)]
struct CallControlTrace {
    last: BTreeMap<(String, u8), Option<Vec<u8>>>,
    telephony: usize,
    console: usize,
}

impl ConsumerHid {
    pub fn with_local_phone_dedup(mut self, enabled: bool) -> Self {
        self.local_phone_dedup = enabled;
        self
    }
    pub fn for_session(session_id: u64, info: &Value, main_display: &str) -> Self {
        Self::for_session_with_outback(session_id, info, main_display, false)
    }
    pub fn for_session_with_outback(session_id: u64, info: &Value, main_display: &str, outback: bool) -> Self {
        let mut hid = Self::from_info_with_outback(info, outback);
        hid.session_id = Some(session_id);
        hid.main_display = Some(display_identity(main_display));
        hid
    }
    pub fn with_call_control_trace(mut self, enabled: bool) -> Self {
        if enabled {
            self.call_control_trace = Some(CallControlTrace::default());
            for (id, device) in &self.devices {
                let telephony_ids: Vec<_> = device.call_control_reports.iter()
                    .filter_map(|(&id, report)| report.telephony.then_some(id)).collect();
                let console_ids: Vec<_> = device.call_control_reports.iter()
                    .filter_map(|(&id, report)| report.console.then_some(id)).collect();
                crate::emit_hid_log(&format!("PHONE-HID: session={:?} device={id} telephony_report_ids={telephony_ids:?} console_report_ids={console_ids:?}", self.session_id));
            }
        }
        self
    }
    pub fn from_info(info:&Value)->Self {
        Self::from_info_with_outback(info, false)
    }
    fn from_info_with_outback(info:&Value, outback: bool)->Self {
        let mut result=Self::default();
        result.outback = outback;
        let mut outback_descriptors = 0;
        let mut capability_logs = 0;
        for devices in device_lists(info) {
            for entry in devices {
                let id = entry.get("uuid").and_then(identity);
                result.advertised.insert(id.clone());
                for target in display_bindings(entry) {
                    let display = crate::airplay::uuid_text(Some(target)).map(|id| display_identity(&id));
                    result.display_targets.entry(id.clone()).or_default().insert(display);
                }
                let descriptor=entry.get("hidDescriptor").or_else(||entry.get("reportDescriptor")).and_then(Value::as_bytes);
                let mut caps = Capabilities::default();
                let parsed = descriptor.and_then(|bytes| Device::parse_caps(bytes, outback, &mut caps));
                // Bound diagnostics independently from routing, including duplicate /info lists.
                if capability_logs < 16 {
                    capability_logs += 1;
                    let capabilities = match (descriptor, &parsed) {
                        (None, _) => "missing".to_owned(),
                        (_, None) => "invalid".to_owned(),
                        _ => caps.names(),
                    };
                    let mode = entry.get("hidInputMode").and_then(Value::as_exact_int).filter(|n| (0..=4).contains(n));
                    crate::emit_hid_log(&format!("HID-CAP: uuid={} inputs=[{capabilities}] declared_mode={mode:?}",
                        id.as_deref().unwrap_or("?").chars().take(64).collect::<String>()));
                }
                let device = parsed.filter(Device::usable);
                if let Some(device) = &device {
                    for &id in device.touch_pads.keys() {
                        result.pad_layouts.insert((id, device.report_bits[&id].div_ceil(8) + usize::from(device.has_ids)));
                    }
                }
                let Some(id) = id else { continue; };
                result.counts.entry(id.clone()).or_default();
                if outback && outback_descriptors < 4 &&
                    device.as_ref().is_none_or(|device| !device.touch_reports.is_empty()) {
                    outback_descriptors += 1;
                    let axes: Vec<_> = device.as_ref().into_iter().flat_map(|device| device.touch_fields.iter())
                        .take(8).map(|((report, slot), fields)| {
                            (*report, *slot, fields.x.map(|field| (field.min, field.max)), fields.y.map(|field| (field.min, field.max)))
                        }).collect();
                    let bytes = descriptor.unwrap_or_default();
                    let device_id: String = id.chars().take(64).collect();
                    crate::emit_hid_log(&format!("HID-LAYOUT: DENSO Outback device={device_id} descriptor_bytes={} prefix={:02x?} report_slot_axis_bounds={axes:?}",
                        bytes.len(), &bytes[..bytes.len().min(128)]));
                }
                if let Some(device)=device {
                    crate::emit_hid_log(&format!("HID-KEY: device={id} descriptor={}B control_fields={} report_ids={} touch_reports={:?} pad_ids={:?}",descriptor.unwrap().len(),device.fields.len(),device.has_ids,device.touch_reports,device.touch_pads.keys()));
                    let target = display_bindings(entry).next().and_then(|v| crate::airplay::uuid_text(Some(v)));
                    let target = target.as_deref().filter(|s| s.len() <= 80 && s.bytes().all(|b| b.is_ascii_graphic()));
                    crate::emit_hid_log(&format!("HID-LAYOUT: device={id} display={} {}", target.unwrap_or("unknown"), device.diagnostic_layout()));
                    result.devices.insert(id,device);
                } else {
                    crate::emit_hid_log(&format!("HID-LAYOUT: device={id} descriptor_bytes={:?} consumer_layout=unavailable; touch fallback preserved",descriptor.map(|d| d.len())));
                }
            }
        }
        crate::emit_hid_log(&format!("HID-KEY: registered input devices={}",result.devices.len()));
        result
    }
    // One observer per AirPlay session, independent of the dispatch queue.
    pub(crate) fn observe_track_hid(&mut self) -> TrackHid {
        let descriptor = match (self.declares_usage(0xc00b5), self.declares_usage(0xc00b6)) {
            (true, true) => "both",
            (true, false) => "next",
            (false, true) => "previous",
            _ if self.devices.is_empty() || self.devices.len() != self.counts.len()
                || self.advertised.contains(&None) => "unknown",
            _ => "none",
        };
        let presses = Arc::default();
        self.track_presses = Some(Arc::clone(&presses));
        TrackHid { descriptor, presses, next: 0, previous: 0, silent_peer: false, ready_generation: None }
    }
    fn diagnostic_summary(&self) -> String {
        let mut devices = Vec::new();
        for (id, counts) in &self.counts {
            let track = self.devices.get(id).map_or("unknown", |device| {
                let declares = |usage| device.fields.iter().any(|f| f.usages.contains(&usage));
                match (declares(0xc00b5), declares(0xc00b6)) {
                    (true, true) => "both",
                    (true, false) => "next",
                    (false, true) => "previous",
                    (false, false) => "none",
                }
            });
            devices.push(format!("uuid={id} track_descriptor={track} reports={} next={} previous={}",
                counts.reports, counts.next, counts.previous));
        }
        format!("devices=[{}] unmatched_reports={} unmatched_next={} unmatched_previous={}",
            devices.join("; "), self.unmatched.reports, self.unmatched.next, self.unmatched.previous)
    }
    fn layout_id(&self, uuid: Option<&Value>, bytes: &[u8]) -> Option<String> {
        if let Some(uuid) = uuid { return identity(uuid); }
        if self.advertised.len() != 1 { return None; }
        let (id, device) = self.devices.iter().next()?;
        // A known touch Report ID still identifies a truncated report. Keep it
        // on the descriptor path so an old pixel-layout fallback cannot tap.
        (bytes.len() < 5 || device.is_touch_report(bytes) || device.matches_report_length(bytes)).then(|| id.clone())
    }

    fn touch_targets_main_display(&self, layout: Option<&String>) -> bool {
        let Some(main) = self.main_display.as_ref() else { return true; };
        let targets_main = |targets: &BTreeSet<Option<String>>| {
            targets.iter().all(|target| target.as_ref() == Some(main))
        };
        if let Some(id) = layout.filter(|id| self.counts.contains_key(*id)) {
            return self.display_targets.get(&Some(id.clone())).is_none_or(targets_main);
        }
        // An unmatched report can use legacy coordinates only if it cannot belong
        // to an advertised foreign touch device, including one without a descriptor.
        self.display_targets.iter().all(|(id, targets)| {
            targets_main(targets) || id.as_ref().and_then(|id| self.devices.get(id))
                .is_some_and(|device| device.touch_reports.is_empty())
        })
    }

    fn touch_pad_id(&self, layout: Option<&String>, bytes: &[u8]) -> Option<u8> {
        if self.pad_layouts.is_empty() { return None; }
        if let Some(key) = layout.filter(|id| self.counts.contains_key(*id)) {
            let device = self.devices.get(key)?;
            let id = if device.has_ids { *bytes.first()? } else { 0 };
            return device.touch_pads.contains_key(&id).then_some(id);
        }
        // A missing or unknown UUID is ambiguous. Consume the report without
        // updating any pad's gesture state, even if no UUID was advertised.
        if self.pad_layouts.contains(&(0, bytes.len())) { return Some(0); }
        bytes.first().copied().filter(|&id| self.pad_layouts.contains(&(id, bytes.len())))
    }

    pub(crate) fn touch_sample(&self, uuid: Option<&Value>, bytes: &[u8], display: (u32, u32)) -> Option<TouchSample> {
        let layout = self.layout_id(uuid, bytes);
        if self.touch_pad_id(layout.as_ref(), bytes).is_some() { return None; }
        if !self.touch_targets_main_display(layout.as_ref()) { return None; }
        let Some(device) = layout.as_ref().and_then(|id| self.devices.get(id)) else {
            return (!self.outback).then(|| TouchSample::legacy(bytes)).flatten();
        };
        let (id, body) = if device.has_ids { let (&id, body) = bytes.split_first()?; (id, body) } else { (0, bytes) };
        if !device.touch_reports.contains(&id) || body.len() * 8 < *device.report_bits.get(&id)? { return None; }
        let mut released = None;
        for (_, fields) in device.touch_fields.range((id, 0)..=(id, usize::MAX)) {
            if let Some(sample) = fields.sample(body, display) {
                if sample.pressed { return Some(sample); }
                released.get_or_insert(sample);
            }
        }
        if self.outback { released } else { released.or_else(|| TouchSample::legacy(body)) }
    }

    pub(crate) fn reject_outback_touch_without_range(&mut self, uuid: Option<&Value>, bytes: &[u8]) -> bool {
        if !self.outback || bytes.is_empty() { return false; }
        let layout = self.layout_id(uuid, bytes);
        if !self.touch_targets_main_display(layout.as_ref()) || layout.as_ref().and_then(|id| self.devices.get(id))
            .is_some_and(|device| !device.is_touch_report(bytes)) { return false; }
        if self.outback_missing_range_logs < 4 {
            self.outback_missing_range_logs += 1;
            crate::emit_hid_log(&format!("HID-INPUT: DENSO Outback session={:?} device={:?} ignored touch without usable descriptor bounds report_bytes={} prefix={:02x?}",
                self.session_id, layout.map(|id| id.chars().take(64).collect::<String>()), bytes.len(), &bytes[..bytes.len().min(24)]));
        }
        true
    }

    pub(crate) fn multi_touch_samples(&self, uuid: Option<&Value>, bytes: &[u8], display: (u32, u32))
        -> Result<Option<MultiTouchReport>, ()> {
        let layout = self.layout_id(uuid, bytes);
        if self.touch_pad_id(layout.as_ref(), bytes).is_some() { return Err(()); }
        if !self.touch_targets_main_display(layout.as_ref()) {
            let device = layout.as_ref().and_then(|id| self.devices.get(id));
            if device.map_or(bytes.len() >= 5, |device| device.is_touch_report(bytes)) { return Err(()); }
        }
        let Some(key) = layout else { return Ok(None); };
        let Some(device) = self.devices.get(&key) else { return Ok(None); };
        let (id, body) = if device.has_ids {
            let Some((&id, body)) = bytes.split_first() else { return Ok(None); };
            (id, body)
        } else { (0, bytes) };
        let fingers = device.touch_fields.range((id, 1)..=(id, usize::MAX));
        let count = fingers.clone().count();
        if count < 2 { return Ok(None); }
        if count > 16 || body.len() * 8 < device.report_bits[&id] { return Err(()); }
        if fingers.clone().any(|(_, fields)| fields.ambiguous_identifier || fields.sample(body, display).is_none()) {
            return Ok(None); // Incomplete descriptors retain the single-contact parser.
        }
        let mut contacts = Vec::with_capacity(count);
        let mut active = BTreeSet::new();
        for (&(_, slot), fields) in fingers {
            let sample = fields.sample(body, display).ok_or(())?;
            if !sample.pressed { continue; }
            let identity = match fields.identifier.or(fields.transducer) {
                Some(field) => TouchIdentity::Identifier(u32::try_from(field.read(body)).map_err(|_| ())?),
                None => TouchIdentity::Slot(slot),
            };
            if !active.insert(identity) { return Err(()); }
            contacts.push((identity, sample));
        }
        Ok(Some(MultiTouchReport { source: (key, id), contacts }))
    }

    #[cfg(test)]
    pub fn report(&mut self,uuid:Option<&Value>,bytes:&[u8])->Option<Vec<u32>> {
        self.report_with_pad_grant(uuid, bytes, || Some((0,0)))
    }

    /// Some = control report consumed (including releases). None = forward to the touch decoder.
    /// Only pad gestures need a live (ownership, viewport) grant. Other controls are independent.
    pub fn report_with_pad_grant(&mut self, uuid: Option<&Value>, bytes: &[u8],
        pad_grant: impl FnOnce() -> Option<(u64, u64)>) -> Option<Vec<u32>> {
        let id=self.layout_id(uuid,bytes);
        if let (Some(trace), Some(id)) = (&mut self.call_control_trace, &id) {
            if let Some((report_id, telephony, raw)) = self.devices.get(id).and_then(|d| d.call_control_sample(bytes)) {
                let (kind, count, limit) = if telephony { ("telephony", &mut trace.telephony, 64) }
                    else { ("console", &mut trace.console, 32) };
                if *count < limit {
                    let key = (id.clone(), report_id);
                    if trace.last.get(&key).map(|last| last.as_deref()) != Some(raw) {
                        trace.last.insert(key, raw.map(<[u8]>::to_vec));
                        *count += 1;
                        let sample = raw.map_or_else(|| "omitted_mixed_layout".into(), |b| format!("{b:02x?}"));
                        crate::emit_hid_log(&format!("PHONE-HID: session={:?} device={id} report_id={report_id} kind={kind} bytes={} raw={sample}", self.session_id, bytes.len()));
                    }
                }
            }
        }
        let previous_scan = self.held_scan();
        let previous_phone = self.local_phone_dedup.then(|| self.held_phone());
        let mut keys = self.decode_report(id.as_ref(), bytes, pad_grant);
        if let Some(edges) = &mut keys {
            if let Some(previous) = previous_phone {
                edges.retain(|key| !is_phone_key(*key) || !previous.contains(key));
            }
            let current_scan = self.held_scan();
            edges.retain(|key| !matches!(key, 0xb3 | 0xb4));
            edges.extend(current_scan.difference(&previous_scan).copied());
            edges.extend(previous_scan.difference(&current_scan).map(|key| key | 0x10000));
        }
        let counts = id.as_ref().and_then(|id| self.counts.get_mut(id)).unwrap_or(&mut self.unmatched);
        counts.reports += 1;
        for key in keys.iter().flatten() {
            match key {
                0xb5 => {
                    counts.next += 1;
                    if let Some(p) = &self.track_presses { p.next.fetch_add(1, Ordering::Relaxed); }
                }
                0xb6 => {
                    counts.previous += 1;
                    if let Some(p) = &self.track_presses { p.previous.fetch_add(1, Ordering::Relaxed); }
                }
                _ => {}
            }
        }
        keys
    }

    fn held_scan(&self) -> BTreeSet<u32> {
        self.devices.values().flat_map(|device| device.pressed.values())
            .chain(self.raw.values()).flat_map(|keys| keys.iter().copied())
            .filter(|key| matches!(key, 0xb3 | 0xb4)).collect()
    }

    fn declares_usage(&self, qualified: u32) -> bool {
        self.devices.values().any(|device| device.declares_usage(qualified))
    }

    fn held_phone(&self) -> BTreeSet<u32> {
        self.devices.values().flat_map(|device| device.pressed.values())
            .flat_map(|keys| keys.iter().copied()).filter(|key| is_phone_key(*key)).collect()
    }

    fn decode_report(&mut self, id: Option<&String>, bytes: &[u8],
        pad_grant: impl FnOnce() -> Option<(u64, u64)>) -> Option<Vec<u32>> {
        let budget=if bytes.len()<5 { &mut self.short_logs } else { &mut self.long_logs };
        let limit=if bytes.len()<5 {64} else {8};
        if *budget<limit {
            *budget+=1;
            let device=id.and_then(|id|self.devices.get(id));
            let layout=device.map(|d|d.diagnostic_report(bytes)).unwrap_or_else(||"layout=unmatched".into());
            // Never dump touch coordinates; short control reports alone get a hex sample.
            let sample=if bytes.len()<5 && !device.is_some_and(|d|d.is_touch_report(bytes)) {format!("{:02x?}",bytes)} else {"omitted-touch-or-long-report".into()};
            crate::emit_hid_log(&format!("HID-INPUT: device={id:?} bytes={} {layout} sample={sample} short_budget={}/64 long_budget={}/8",bytes.len(),self.short_logs,self.long_logs));
        }
        if let Some(report_id) = self.touch_pad_id(id, bytes) {
            if !self.touch_targets_main_display(id) { return Some(vec![]); }
            let Some(device) = id.and_then(|id| self.devices.get_mut(id)) else { return Some(vec![]); };
            let Some(grant) = pad_grant() else { return Some(vec![]); };
            let body = device.matches_report_length(bytes).then(|| &bytes[usize::from(device.has_ids)..]);
            let key = device.touch_pads.get_mut(&report_id).and_then(|pad| pad.swipe(body, grant));
            return Some(key.into_iter().collect());
        }
        let pause_without_toggle = !self.declares_usage(0x000c_00cd);
        if let Some(device)=id.and_then(|id|self.devices.get_mut(id)) {
            if device.is_touch_report(bytes) { return None; }
            let mut edges = device.report(bytes);
            if pause_without_toggle {
                for key in &mut edges {
                    if *key == 0xb1 { *key = PAUSE_NO_TOGGLE; }
                }
            }
            return Some(edges);
        }
        if bytes.len()>=5 {
            // A declared device lacking a usable descriptor keeps legacy touch decoding.
            // Otherwise an unresolved report matching a control layout must not become a tap.
            let declared = id.is_some_and(|id| self.counts.contains_key(id));
            let possible_control = !declared && self.devices.values().any(|d|
                d.matches_report_length(bytes) && !d.is_touch_report(bytes));
            return possible_control.then(Vec::new);
        }
        if !self.devices.is_empty() { return Some(vec![]); }
        // Without a descriptor only unambiguous direct Usage IDs are supported. 0x04 is not hardcoded.
        let value=match bytes { [v]=>*v as u32,[lo,hi]=>u16::from_le_bytes([*lo,*hi]) as u32,_=>u32::MAX };
        if value==0||supported(value) {
            let down=if value==0 {BTreeSet::new()} else {BTreeSet::from([value])};
            let previous=self.raw.entry(id.cloned().unwrap_or_default()).or_default();
            let mut edges:Vec<u32>=down.difference(previous).copied().collect();
            if previous.contains(&0xcf)&&!down.contains(&0xcf){edges.push(crate::voice_key::HID_UP);}
            *previous=down;return Some(edges);
        }
        if self.unknown<10 {
            self.unknown+=1;
            crate::emit_hid_log(&format!("HID-KEY: unresolved device={id:?} report={bytes:02x?}; need consumer descriptor, not guessing usage"));
        }
        Some(vec![])
    }
}

#[cfg(test)]
#[test]
fn outback_uses_declared_digitizer_bounds_and_does_not_fall_back_to_raw_pixels() {
    let descriptor = [
        0x05, 0x0d, 0x09, 0x02, 0xa1, 0x01, // Digitizer pen application
        0x09, 0x42, 0x15, 0, 0x25, 1, 0x75, 1, 0x95, 1, 0x81, 2,
        0x75, 7, 0x81, 3,
        0x05, 1, 0x09, 0x30, 0x09, 0x31, 0x15, 0, 0x26, 0xff, 0x3f,
        0x75, 16, 0x95, 2, 0x81, 2, 0xc0,
    ];
    let info = |descriptor: &[u8]| Value::dict(vec![("hidDevices", Value::array(vec![
        Value::dict(vec![("uuid", Value::str("touch")), ("hidDescriptor", Value::Data(descriptor.to_vec()))]),
    ]))]);
    let uuid = Value::str("touch");
    let payload = [1, 0, 0x20, 0, 0x10];
    let declared = ConsumerHid::for_session_with_outback(1, &info(&descriptor), "main", true);
    assert_eq!(declared.touch_sample(Some(&uuid), &payload, (1001, 1001)),
        Some(TouchSample { pressed: true, x: 500, y: 250 }));
    let missing = ConsumerHid::for_session_with_outback(1, &info(&[]), "main", true);
    assert_eq!(missing.touch_sample(Some(&uuid), &payload, (1001, 1001)), None);
    let generic = ConsumerHid::for_session(1, &info(&[]), "main");
    assert_eq!(generic.touch_sample(Some(&uuid), &payload, (1001, 1001)),
        Some(TouchSample { pressed: true, x: 8192, y: 4096 }));
}

impl Drop for ConsumerHid {
    fn drop(&mut self) {
        if let Some(id) = self.session_id {
            crate::emit_hid_log(&format!("WIFI-IAP#{id}: AirPlay HID END {}", self.diagnostic_summary()));
        }
    }
}
