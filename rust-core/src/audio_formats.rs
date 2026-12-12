//! Match receiver /info format declarations only. SETUP still names the
//! requested role, and responses and audioLatencies have their own rules.
use crate::bplist::Value;

#[derive(Clone, Copy, Debug, Eq, Ord, PartialEq, PartialOrd)]
pub(crate) enum Priority {
    Exact,
    Default,
    Compatibility,
}

// xiap2 parseAudioFormats (0x20ad4, 0xc6d58): missing audioType is
// compatibility. An invalid or unrelated explicit role is never a wildcard.
fn priority(row: &Value, stream: i64, role: &str) -> Option<Priority> {
    if row.get("type")?.as_int()? != stream {
        return None;
    }
    match row.get("audioType") {
        None => Some(Priority::Compatibility),
        Some(value) => match value.as_str()? {
            name if name == role => Some(Priority::Exact),
            "default" => Some(Priority::Default),
            "compatibility" => Some(Priority::Compatibility),
            _ => None,
        },
    }
}

// Choose one role before testing codecs. Keep separate rows so callers
// requiring duplex audio can verify both directions on the very same row.
pub(crate) fn rows<'a>(
    info: &'a Value,
    stream: i64,
    role: &'static str,
) -> impl Iterator<Item = (Priority, &'a Value)> + Clone {
    let matches = info
        .get("audioFormats")
        .and_then(Value::as_array)
        .into_iter()
        .flatten()
        .filter_map(move |row| Some((priority(row, stream, role)?, row)));
    let best = matches.clone().map(|(rank, _)| rank).min();
    matches.filter(move |(rank, _)| Some(*rank) == best)
}
