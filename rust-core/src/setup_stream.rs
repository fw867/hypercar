//! Select the media description returned by a SETUP response.
use crate::bplist::Value;

/// Explicit type always wins. Only a single untyped dictionary is safe to infer,
/// and only for software receivers known to omit the echoed type.
pub(crate) fn select(root: &Value, expected: i64, software_receiver: bool) -> Result<&Value, String> {
    let row = select_inner(root, expected, software_receiver, None)?;
    // The enclosing SETUP can succeed while a particular display is refused.
    // Only the addressed stream decides whether its dataPort can be used.
    if row.get("status").is_some_and(|status| status.as_int() != Some(0)) {
        return Err(format!("SETUP type{expected} rejected or invalid stream status"));
    }
    Ok(row)
}

/// Only disambiguate repeated audio types. A single candidate still goes through
/// the caller's existing ID policy, including receivers that omit the echo.
pub(crate) fn select_audio(root: &Value, expected: i64, id: i64, software_receiver: bool) -> Result<&Value, String> {
    select_inner(root, expected, software_receiver, Some(id))
}

fn select_inner(root: &Value, expected: i64, software_receiver: bool, audio_id: Option<i64>) -> Result<&Value, String> {
    let streams = root.get("streams").and_then(Value::as_array)
        .ok_or_else(|| "SETUP response has no streams".to_string())?;
    let by_type = streams.iter().filter(|stream| stream.get("type").and_then(Value::as_int) == Some(expected));
    let mut matching = by_type.clone();
    if let Some(stream) = matching.next() {
        if matching.next().is_none() { return Ok(stream); }
        if let Some(id) = audio_id {
            let mut tagged = by_type.filter(|row| row.get("streamConnectionID").and_then(Value::as_int) == Some(id));
            if let (Some(row), None) = (tagged.next(), tagged.next()) { return Ok(row); }
        }
        return Err(format!("SETUP response has ambiguous stream type {expected}"));
    }
    if software_receiver && streams.len() == 1 && streams[0].as_dict().is_some() && streams[0].get("type").is_none() {
        return Ok(&streams[0]);
    }
    if audio_id.is_some() { return Err(format!("SETUP omitted type{expected} stream")); }
    Err(format!("SETUP response has no matching stream type {expected}"))
}

#[cfg(test)]
mod tests {
    use super::*;
    fn stream(kind: Option<Value>, port: i64) -> Value {
        let mut fields = vec![("dataPort", Value::int(port))];
        if let Some(kind) = kind { fields.push(("type", kind)); }
        Value::dict(fields)
    }
    fn response(streams: Vec<Value>) -> Value {
        Value::dict(vec![("streams", Value::array(streams))])
    }
    #[test]
    fn receiver_compat_display_status_is_local_to_the_selected_stream() {
        let row = |kind, code| Value::dict(vec![("type", Value::int(kind)), ("status", code), ("dataPort", Value::int(5678))]);
        for (kind, other) in [(110, 111), (111, 110)] {
            for code in [Value::real(-1.0), Value::real(0.5), Value::str("0")] {
                let wire = crate::bplist::encode(&response(vec![row(kind, code), row(other, Value::real(0.0))]));
                let root = crate::bplist::parse_rtsp(&wire).unwrap();
                assert!(select(&root, kind, false).is_err());
                assert!(select(&root, other, false).is_ok());
            }
        }
        let untyped = response(vec![Value::dict(vec![("status", Value::int(1)), ("dataPort", Value::int(5678))])]);
        assert!(select(&untyped, 110, true).is_err());
    }

    #[test]
    fn selects_requested_screen_pcm_and_aac_instead_of_first_stream() {
        for expected in [110, 100, 102] {
            let root = response(vec![stream(Some(Value::int(999)), 1234), stream(Some(Value::int(expected)), 5678)]);
            assert_eq!(select(&root, expected, false).unwrap().get("dataPort").and_then(Value::as_int), Some(5678));
        }
    }
    #[test]
    fn audio_setup_multistream_requires_unique_type_and_connection() {
        let row = |kind, id| Value::dict(vec![("type", Value::int(kind)), ("streamConnectionID", id)]);
        for kind in [100, 101, 102, 103, 107] {
            let current = row(kind, Value::int(42));
            let previous = row(kind, Value::int(41));
            let other = row(110, Value::int(42));
            for rows in [
                vec![previous.clone(), other.clone(), current.clone()],
                vec![current.clone(), previous.clone(), other.clone()],
            ] {
                let root = response(rows);
                assert_eq!(select_audio(&root, kind, 42, false).unwrap(), &current);
                assert!(select(&root, kind, false).is_err());
            }
            for rows in [
                vec![current.clone(), previous.clone(), current.clone()],
                vec![previous.clone(), row(kind, Value::int(43)), other],
                vec![previous.clone(), row(kind, Value::str("42"))],
                vec![previous.clone(), stream(Some(Value::int(kind)), 5678)],
            ] {
                assert!(select_audio(&response(rows), kind, 42, true).is_err());
            }
        }
    }
    #[test]
    fn audio_setup_multistream_matches_all_64_connection_id_bits() {
        let id = i64::MIN | 42;
        let row = |n| Value::dict(vec![("type", Value::int(103)), ("streamConnectionID", Value::int(n))]);
        let root = response(vec![row(42), row(id)]);
        let decoded = crate::bplist::parse(&crate::bplist::encode(&root)).unwrap();
        assert_eq!(select_audio(&decoded, 103, id, false).unwrap(), &row(id));
        assert_eq!(select_audio(&decoded, 103, 42, false).unwrap(), &row(42));
    }
    #[test]
    fn audio_setup_single_row_preserves_caller_id_policy_and_software_fallback() {
        // Initial type 102 and replacement SETUP apply different ID checks after selection.
        let row = Value::dict(vec![("type", Value::int(102)), ("streamConnectionID", Value::int(41))]);
        assert_eq!(select_audio(&response(vec![row.clone()]), 102, 42, false).unwrap(), &row);
        let untyped = response(vec![stream(None, 1234)]);
        assert!(select_audio(&untyped, 100, 42, false).is_err());
        assert!(select_audio(&untyped, 100, 42, true).is_ok());
        let mixed = response(vec![stream(None, 1234), stream(Some(Value::int(110)), 5678)]);
        assert!(select_audio(&mixed, 100, 42, true).is_err());
    }
    #[test]
    fn rejects_ambiguous_duplicate_requested_types() {
        for expected in [110, 100, 102] {
            for software in [false, true] {
                let root = response(vec![stream(Some(Value::int(expected)), 1234), stream(Some(Value::int(expected)), 5678)]);
                assert!(select(&root, expected, software).is_err());
            }
        }
    }
    #[test]
    fn rejects_explicit_wrong_or_malformed_type_even_with_valid_port() {
        for kind in [Value::int(100), Value::str("110"), Value::Null] {
            assert!(select(&response(vec![stream(Some(kind), 1234)]), 110, true).is_err());
        }
    }
    #[test]
    fn keeps_single_untyped_software_receiver_response_compatible() {
        for expected in [110, 100, 102] {
            let root = response(vec![stream(None, 1234)]);
            let decoded = crate::bplist::parse(&crate::bplist::encode(&root)).unwrap();
            assert_eq!(select(&decoded, expected, true).unwrap().get("dataPort").and_then(Value::as_int), Some(1234));
        }
    }
    #[test]
    fn car_requires_explicit_type() {
        assert!(select(&response(vec![stream(None,1234)]),110,false).is_err());
    }
    #[test]
    fn does_not_guess_untyped_stream_in_mixed_response() {
        assert!(select(&response(vec![stream(None,1234),stream(Some(Value::int(100)),5678)]),110,true).is_err());
        assert!(select(&response(vec![stream(None,1234),stream(None,5678)]),110,true).is_err());
    }
    #[test]
    fn rejects_missing_empty_and_non_dictionary_streams() {
        for root in [Value::dict(vec![]),response(vec![]),response(vec![Value::int(110)])] {
            assert!(select(&root,110,false).is_err());
        }
    }
}

