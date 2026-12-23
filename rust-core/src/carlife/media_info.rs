//! CarlifeMediaInfo (0x10035). Keep cover bytes out of the JSON metadata path.
use serde::Serialize;

pub(super) const MEDIA_INFO: u32 = 0x10035;

#[derive(Default, Serialize)]
#[serde(rename_all = "camelCase")]
struct Entry<'a> {
    source: &'a str,
    title: &'a str,
    artist: &'a str,
    album: &'a str,
    duration: u32,
    count: u32,
    song_id: &'a str,
    #[serde(skip)]
    artwork: Option<&'a [u8]>,
}

/// iAP2 FileTransfer sends the JPEG bytes as-is; keep unsupported formats out of the wire path.
fn is_image(data: &[u8]) -> bool {
    data.starts_with(&[0xff, 0xd8, 0xff])
}

struct Fields<'a>(&'a [u8]);

impl<'a> Fields<'a> {
    fn number(&mut self) -> Option<u64> {
        let (value, next) = super::pb_read_varint(self.0, 0)?;
        if next == 10 && self.0[9] > 1 { return None; }
        self.0 = &self.0[next..];
        Some(value)
    }

    fn next(&mut self) -> Option<(u64, u64, &'a [u8])> {
        let tag = self.number()?;
        if !(1..=0x1fff_ffff).contains(&(tag >> 3)) { return None; }
        let len = match tag & 7 {
            0 => return Some((tag, self.number()?, &[])),
            1 => 8,
            2 => usize::try_from(self.number()?).ok()?,
            5 => 4,
            _ => return None,
        };
        let data = self.0.get(..len)?;
        self.0 = &self.0[len..];
        Some((tag, 0, data))
    }
}

fn entry(payload: &[u8]) -> Option<Entry<'_>> {
    let mut fields = Fields(payload);
    let mut song = Entry::default();
    let mut seen = 0u16;
    while !fields.0.is_empty() {
        let (tag, n, data) = fields.next()?;
        let key = tag >> 3;
        if key > 9 { continue; }
        if seen & (1 << key) != 0 { return None; }
        seen |= 1 << key;
        let text = || {
            if data.len() > 512 || data.contains(&0) { return None; }
            std::str::from_utf8(data).ok().map(str::trim)
        };
        match tag {
            0x0a => song.source = text()?,
            0x12 => song.title = text()?,
            0x1a => song.artist = text()?,
            0x22 => song.album = text()?,
            0x2a => if is_image(data) { song.artwork = Some(data); },
            0x48 => (), // playback mode
            0x30 if n <= 86_400_000 => song.duration = if n <= 3600 { n as u32 * 1000 } else { n as u32 },
            0x38 if n <= i32::MAX as u64 => song.count = n as u32,
            0x42 => song.song_id = text()?,
            _ => return None,
        }
    }
    Some(song)
}

pub(super) fn decode_parts(payload: &[u8]) -> Option<(String, Option<Vec<u8>>)> {
    if payload.len() > u16::MAX as usize { return None; }
    let mut fields = Fields(payload);
    let mut songs = Vec::new();
    match payload.first()? {
        0x0a => songs.push(entry(payload)?),
        0x08 => {
            let (_, count, _) = fields.next()?;
            if count > 16 { return None; }
            for _ in 0..count {
                let (0x12, _, item) = fields.next()? else { return None };
                songs.push(entry(item)?);
            }
            if !fields.0.is_empty() { return None; }
        }
        _ => return None,
    }
    let artwork = if songs.len() == 1 {
        songs[0].artwork.map(|bytes| bytes.to_vec())
    } else { None };
    serde_json::to_string(&songs).ok().map(|json| (json, artwork))
}

#[cfg(test)]
pub(super) fn decode(payload: &[u8]) -> Option<String> {
    decode_parts(payload).map(|(json, _)| json)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::carlife::proto;

    fn track(duration: u64) -> Vec<u8> {
        let mut item = Vec::new();
        proto::string(&mut item, 1, "source");
        proto::string(&mut item, 2, "Song");
        proto::string(&mut item, 3, "Artist");
        proto::string(&mut item, 4, "Album");
        let mut art = vec![0xff, 0xd8, 0xff];
        art.extend(vec![0xff; 12_000]);
        proto::bytes(&mut item, 5, &art);
        proto::varint(&mut item, 6, duration);
        proto::varint(&mut item, 7, 9);
        proto::string(&mut item, 8, "777");
        item.extend_from_slice(&[0x55, 1, 2, 3, 4]);
        item
    }

    #[test]
    fn direct_and_wrapped_metadata_skip_artwork_and_keep_song_id() {
        let data = decode(&track(123)).unwrap();
        assert!(data.len() < 256);
        let (parts_json, artwork) = decode_parts(&track(123)).unwrap();
        assert_eq!(data, parts_json);
        assert_eq!(artwork.as_deref(), Some(&{
            let mut expected = vec![0xff, 0xd8, 0xff];
            expected.extend(vec![0xff; 12_000]);
            expected
        }[..]));
        let mut items = vec![8, 1];
        proto::bytes(&mut items, 2, &track(123_000));
        assert_eq!(Some(&data), decode(&items).as_ref());
        assert!(decode_parts(&items).unwrap().1.is_some());
        let item: serde_json::Value = serde_json::from_str(&data).unwrap();
        assert_eq!(item[0]["songId"], "777");
        assert_eq!(item[0]["duration"], 123000);
        assert_eq!(item[0]["count"], 9);
        items[1] = 2;
        proto::bytes(&mut items, 2, &track(193));
        let list: serde_json::Value = serde_json::from_str(&decode(&items).unwrap()).unwrap();
        assert_eq!(list[1]["duration"], 193000);
        assert!(decode_parts(&items).unwrap().1.is_none());
    }

    #[test]
    fn artwork_requires_jpeg_and_payload_fits_the_cmd_frame() {
        let mut invalid = Vec::new();
        proto::string(&mut invalid, 1, "source");
        proto::string(&mut invalid, 2, "Song");
        proto::bytes(&mut invalid, 5, &[1, 2, 3, 4]);
        assert!(decode_parts(&invalid).unwrap().1.is_none());
        for non_jpeg in [
            vec![0x89, b'P', b'N', b'G', 0x0d, 0x0a, 0x1a, 0x0a, 0, 0],
            b"RIFF1234WEBPxxxxxxxx".to_vec(),
        ] {
            let mut item = Vec::new();
            proto::string(&mut item, 1, "source");
            proto::string(&mut item, 2, "Song");
            proto::bytes(&mut item, 5, &non_jpeg);
            assert!(decode_parts(&item).unwrap().1.is_none());
        }
        let mut oversized = Vec::new();
        proto::string(&mut oversized, 1, "source");
        proto::string(&mut oversized, 2, "Song");
        let mut art = vec![0xff, 0xd8, 0xff];
        art.extend(vec![0xff; u16::MAX as usize]);
        proto::bytes(&mut oversized, 5, &art);
        assert!(decode_parts(&oversized).is_none());
    }

    #[test]
    fn invalid_counts_duplicate_keys_overflows_and_malformed_lengths_are_rejected() {
        let mut data = track(193);
        proto::string(&mut data, 8, "456");
        assert!(decode(&data).is_none());
        let mut list = vec![8, 2];
        proto::bytes(&mut list, 2, &track(193));
        assert!(decode(&list).is_none());
        for suffix in [&[0x12, 10][..], &[0x0f], &[0x0a, 1, 0xff], &[0x60, 0x80],
            &[0x60, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0x02]] {
            let mut input = track(193);
            input.extend_from_slice(suffix);
            assert!(decode(&input).is_none());
        }
    }
}
