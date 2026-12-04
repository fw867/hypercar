//! Type 101 raw AAC-ELD, R14G17 bit 32: 48 kHz mono, 480 samples per AU.
use crate::call_aac_eld::{valid_au_size, validate_asc, SAMPLES_PER_AU};
use oxideav_aac::encoder::{EncoderConfig, StreamEncoder};
use std::io;

pub(crate) struct NavigationEncoder {
    codec: Box<StreamEncoder>,
    overlap_pending: bool,
}

impl NavigationEncoder {
    pub(crate) fn new() -> io::Result<Self> {
        let config = EncoderConfig::new(48_000, 1, 64_000);
        let codec = StreamEncoder::new_eld(config, SAMPLES_PER_AU).map_err(io::Error::other)?;
        let asc = codec.audio_specific_config().map_err(io::Error::other)?;
        validate_asc(&asc, 48_000).map_err(io::Error::other)?;
        Ok(Self {
            codec: Box::new(codec),
            overlap_pending: false,
        })
    }

    pub(crate) fn overlap_pending(&self) -> bool {
        self.overlap_pending
    }

    pub(crate) fn encode(&mut self, stereo: &[i16]) -> io::Result<Vec<u8>> {
        let au = if stereo.is_empty() {
            self.codec.finish_access_unit()
        } else {
            if stereo.len() % 2 != 0 || stereo.len() > 2 * SAMPLES_PER_AU {
                return Err(io::Error::other("invalid navigation stereo PCM frame"));
            }
            let mut mono = [0; SAMPLES_PER_AU];
            for (sample, pair) in mono.iter_mut().zip(stereo.chunks_exact(2)) {
                *sample = ((i32::from(pair[0]) + i32::from(pair[1])) / 2) as i16;
            }
            self.codec.encode_access_unit(&mono)
        }
        .map_err(io::Error::other)?;
        if !valid_au_size(au.len()) {
            return Err(io::Error::other("invalid navigation AAC-ELD AU size"));
        }
        self.overlap_pending = !stereo.is_empty();
        Ok(au)
    }
}
