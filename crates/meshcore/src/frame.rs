use alloc::vec::Vec;

use crate::WireError;

pub const MAX_FRAME_PAYLOAD_LEN: usize = 176;
pub const LEGACY_MAX_FRAME_PAYLOAD_LEN: usize = 172;
pub const LOG_RX_DATA_HEADER_LEN: usize = 3;

pub fn encode_outbound_frame(payload: &[u8]) -> Result<Vec<u8>, WireError> {
    let len = payload.len();
    let max = MAX_FRAME_PAYLOAD_LEN;
    if len == 0 {
        return Err(WireError::EmptyFrame);
    }
    if len > max {
        return Err(WireError::FrameLengthExceeded { len, max });
    }
    let [lo, hi] = (len as u16).to_le_bytes();
    let mut frame = Vec::with_capacity(3 + len);
    frame.extend_from_slice(&[b'<', lo, hi]);
    frame.extend_from_slice(payload);
    Ok(frame)
}

const MAX_FRAMER_CHUNK_LEN: usize = 512;

#[derive(Debug, Clone, Default)]
pub struct StreamFramer {
    buf: Vec<u8>,
}

impl StreamFramer {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn clear(&mut self) {
        self.buf.clear();
    }

    pub fn buffered_len(&self) -> usize {
        self.buf.len()
    }

    pub fn decode_chunk(&mut self, mut chunk: &[u8]) -> Vec<Vec<u8>> {
        let mut out = Vec::new();
        while !chunk.is_empty() {
            let take = chunk.len().min(MAX_FRAMER_CHUNK_LEN);
            self.buf.extend_from_slice(&chunk[..take]);
            chunk = &chunk[take..];

            let mut idx = 0;
            let mut incomplete = false;
            while let Some(rel) = self.buf[idx..].iter().position(|&b| b == b'>') {
                idx += rel;
                let &[_, lo, hi, ref rest @ ..] = &self.buf[idx..] else {
                    incomplete = true;
                    break;
                };
                let len = usize::from(u16::from_le_bytes([lo, hi]));
                if len == 0 || len > MAX_FRAME_PAYLOAD_LEN {
                    idx += 1;
                    continue;
                }
                let Some(payload) = rest.get(..len) else {
                    incomplete = true;
                    break;
                };
                out.push(payload.to_vec());
                idx += 3 + len;
            }
            if incomplete {
                self.buf.drain(..idx);
            } else {
                self.buf.clear();
            }
        }
        out
    }
}
