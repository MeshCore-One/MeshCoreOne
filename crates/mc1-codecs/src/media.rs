use std::{borrow::Cow, mem, ops::RangeInclusive};

use crate::dedup::content_based_dedup_key;
pub use meshcore::protocol_limits::{
    MAX_CHANNEL_TEXT_BYTES_FALLBACK, MAXIMUM_CHANNEL_DATA_BYTES, max_channel_text_bytes,
};
use thiserror::Error;

const ALPHABET: &[u8; 91] =
    b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789!#$%&()*+,./:;<=>?@[]^_`{|}~\"";
const RADIX: u32 = 91;
const INVALID_DIGIT: u8 = 0xFF;
const DECODE_TABLE: [u8; 256] = {
    let mut t = [INVALID_DIGIT; 256];
    let mut i = 0;
    while i < 91 {
        t[ALPHABET[i] as usize] = i as u8;
        i += 1;
    }
    t
};

#[derive(Debug, Error, PartialEq, Eq)]
pub enum Base91Error {
    #[error("invalid base91 character")]
    InvalidCharacter,
}

pub fn is_base91_text(text: &str) -> bool {
    !text.is_empty()
        && text
            .bytes()
            .all(|b| DECODE_TABLE[b as usize] != INVALID_DIGIT)
}

pub fn encode_base91(data: &[u8]) -> String {
    let (mut out, mut q, mut b) = (
        String::with_capacity(data.len().saturating_mul(2)),
        0u32,
        0u32,
    );
    for &byte in data {
        q |= u32::from(byte) << b;
        b += 8;
        if b >= 14 {
            let (v, n) = if (q & 0x1FFF) > 88 {
                (q & 0x1FFF, 13)
            } else {
                (q & 0x3FFF, 14)
            };
            q >>= n;
            b -= n;
            out.push(ALPHABET[(v % RADIX) as usize] as char);
            out.push(ALPHABET[(v / RADIX) as usize] as char);
        }
    }
    if b > 0 {
        out.push(ALPHABET[(q % RADIX) as usize] as char);
        if b > 7 || q >= RADIX {
            out.push(ALPHABET[(q / RADIX) as usize] as char);
        }
    }
    out
}

pub fn decode_base91(text: &str) -> Result<Vec<u8>, Base91Error> {
    let (mut out, mut pend, mut q, mut b) = (Vec::with_capacity(text.len()), None, 0u32, 0u32);
    for &byte in text.as_bytes() {
        let d = DECODE_TABLE[byte as usize];
        if d == INVALID_DIGIT {
            return Err(Base91Error::InvalidCharacter);
        }
        match pend.take() {
            None => pend = Some(u32::from(d)),
            Some(first) => {
                let v = first + u32::from(d) * RADIX;
                q |= v << b;
                b += if (v & 0x1FFF) > 88 { 13 } else { 14 };
                while b >= 8 {
                    out.push((q & 0xFF) as u8);
                    q >>= 8;
                    b -= 8;
                }
            }
        }
    }
    if let Some(last) = pend {
        out.push(((q | (last << b)) & 0xFF) as u8);
    }
    Ok(out)
}

pub const MCO_IMAGE_APP_DATA_TYPE: u16 = 0x0120;
pub const MESH_SEQ_APP_DATA_TYPE: u16 = 0x0180;
pub const CHANNEL_DATA_MIN_FIRMWARE_VERSION: u8 = 11;
pub const DATAGRAM_MATCH_WINDOW_SECONDS: u32 = 300;
const SQ1: &str = "sq1:";
const DUR: [usize; 8] = [1, 2, 3, 4, 6, 8, 12, 16];
const TRAILING_PUNCT: &[char] = &['.', ',', ')', '!', '?', ':', '"'];

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct PreparedChannelMessage {
    pub canonical_text: String,
    pub sender_node_name: Option<String>,
    pub force_group_text: bool,
    pub wire_byte_count: u32,
    pub max_wire_bytes: u32,
}

#[derive(Debug, Clone, PartialEq, Eq, Error)]
pub enum ChannelMessagePreflightError {
    #[error("channel message exceeds maximum length ({actual} > {max} bytes)")]
    MessageTooLong { max: usize, actual: usize },
    #[error("channel data requires firmware version 11 or newer")]
    ChannelDataUnsupported,
    #[error("invalid channel datagram payload")]
    InvalidDatagramPayload,
    #[error("radio is not connected")]
    NotConnected,
}

fn prepared_msg(
    canonical_text: String,
    sender_node_name: Option<String>,
    force_group_text: bool,
    wire_bytes: usize,
    max_bytes: usize,
) -> Result<PreparedChannelMessage, ChannelMessagePreflightError> {
    if wire_bytes > max_bytes {
        return Err(ChannelMessagePreflightError::MessageTooLong {
            max: max_bytes,
            actual: wire_bytes,
        });
    }
    Ok(PreparedChannelMessage {
        canonical_text,
        sender_node_name,
        force_group_text,
        wire_byte_count: u32::try_from(wire_bytes).unwrap_or(u32::MAX),
        max_wire_bytes: u32::try_from(max_bytes).unwrap_or(u32::MAX),
    })
}

pub fn prepare_channel_message_for_device(
    text: &str,
    device: Option<(&str, u8)>,
    force_group_text: bool,
) -> Result<PreparedChannelMessage, ChannelMessagePreflightError> {
    if let Some((node_name, firmware_version)) = device {
        return prepare_channel_message(text, node_name, firmware_version, force_group_text);
    }
    if is_mco_image_text(text) || parse_channel_mesh_seq(text).is_some() {
        return Err(ChannelMessagePreflightError::NotConnected);
    }
    prepared_msg(
        text.to_owned(),
        None,
        true,
        text.len(),
        MAX_CHANNEL_TEXT_BYTES_FALLBACK,
    )
}

fn strip_sq1_body(text: &str) -> Option<&str> {
    let body = text
        .trim_matches(|c: char| is_dropped_text_scalar(c as u32))
        .strip_prefix(SQ1)?;
    if is_token_whitespace_scalar(body.chars().next()? as u32) {
        return None;
    }
    Some(body)
}

fn parse_sq1_body(body: &str) -> Option<(String, Vec<u8>)> {
    let cleaned = clean_mesh_seq_text(body);
    if cleaned.is_empty() || cleaned.len() > 240 || !is_base91_text(&cleaned) {
        return None;
    }
    let raw = decode_base91(&cleaned).ok()?;
    if raw.is_empty() || encode_base91(&raw) != cleaned || !is_valid_v4_song(&raw) {
        return None;
    }
    Some((cleaned, raw))
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum MeshSeqPastedBody {
    Valid {
        canonical_text: String,
        raw_payload: Vec<u8>,
    },
    Oversized {
        cleaned_body_bytes: u32,
    },
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct MeshSeqSpanUtf16 {
    pub start_utf16: u32,
    pub end_utf16: u32,
    pub canonical_text: String,
    pub raw_payload: Vec<u8>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct MeshSeqChatParse {
    pub spans: Vec<MeshSeqSpanUtf16>,
    pub prose_text: String,
}

pub fn trim_mesh_seq_text_edges(text: &str) -> String {
    text.trim_matches(|c: char| is_dropped_text_scalar(c as u32))
        .to_owned()
}

pub fn parse_pasted_mesh_seq(
    text: &str,
    max_body_bytes: Option<usize>,
) -> Option<MeshSeqPastedBody> {
    let body = strip_sq1_body(text)?;
    let cleaned = clean_mesh_seq_text(body);
    if cleaned.is_empty() || !is_base91_text(&cleaned) {
        return None;
    }
    if max_body_bytes.is_some_and(|max| cleaned.len() > max) {
        return Some(MeshSeqPastedBody::Oversized {
            cleaned_body_bytes: u32::try_from(cleaned.len()).unwrap_or(u32::MAX),
        });
    }
    let raw = decode_base91(&cleaned).ok()?;
    if raw.is_empty() || encode_base91(&raw) != cleaned {
        return None;
    }
    Some(MeshSeqPastedBody::Valid {
        canonical_text: format!("{SQ1}{cleaned}"),
        raw_payload: raw,
    })
}

pub fn parse_channel_mesh_seq(text: &str) -> Option<(String, Vec<u8>)> {
    let (cleaned, raw) = parse_sq1_body(strip_sq1_body(text)?)?;
    Some((format!("{SQ1}{cleaned}"), raw))
}

pub fn parse_mesh_seq_chat(text: &str) -> Option<MeshSeqChatParse> {
    if !text.contains(SQ1) {
        return None;
    }
    let byte_spans = find_mesh_seq_spans(text);
    if byte_spans.is_empty() {
        return None;
    }
    let prose_text = build_prose_text(text, &byte_spans);
    let mut spans = Vec::with_capacity(byte_spans.len());
    let mut prev_byte = 0usize;
    let mut utf16_pos = 0usize;
    for &(start_byte, end_byte) in &byte_spans {
        utf16_pos += text[prev_byte..start_byte]
            .chars()
            .map(char::len_utf16)
            .sum::<usize>();
        let start_utf16 = utf16_pos;
        utf16_pos += text[start_byte..end_byte]
            .chars()
            .map(char::len_utf16)
            .sum::<usize>();
        let end_utf16 = utf16_pos;
        prev_byte = end_byte;
        let (cleaned, raw_payload) = parse_sq1_body(&text[start_byte + SQ1.len()..end_byte])?;
        spans.push(MeshSeqSpanUtf16 {
            start_utf16: u32::try_from(start_utf16).unwrap_or(u32::MAX),
            end_utf16: u32::try_from(end_utf16).unwrap_or(u32::MAX),
            canonical_text: format!("{SQ1}{cleaned}"),
            raw_payload,
        });
    }
    Some(MeshSeqChatParse { spans, prose_text })
}

pub fn prepare_channel_message(
    text: &str,
    node_name: &str,
    firmware_version: u8,
    force_group_text: bool,
) -> Result<PreparedChannelMessage, ChannelMessagePreflightError> {
    if is_mco_image_text(text) {
        let trimmed = text.trim();
        let app_payload = mco_image_app_payload_from_text(trimmed)
            .ok_or(ChannelMessagePreflightError::InvalidDatagramPayload)?;
        let sender = (!node_name.is_empty()).then(|| node_name.to_owned());
        if !force_group_text {
            if is_mco_image_channel_data_text(trimmed) {
                if firmware_version < CHANNEL_DATA_MIN_FIRMWARE_VERSION {
                    return Err(ChannelMessagePreflightError::ChannelDataUnsupported);
                }
                if node_name.is_empty() {
                    return Err(ChannelMessagePreflightError::InvalidDatagramPayload);
                }
                let envelope_len = channel_app_data_envelope_len(app_payload.len(), node_name);
                return prepared_msg(
                    trimmed.to_owned(),
                    sender,
                    false,
                    envelope_len,
                    MAXIMUM_CHANNEL_DATA_BYTES,
                );
            }
            if app_payload[0] == 0x13 && firmware_version >= CHANNEL_DATA_MIN_FIRMWARE_VERSION {
                if node_name.is_empty() {
                    return Err(ChannelMessagePreflightError::InvalidDatagramPayload);
                }
                let wrapped = wrap_v3_mco_image_body(&app_payload[1..])
                    .ok_or(ChannelMessagePreflightError::InvalidDatagramPayload)?;
                let promoted = format!("im4:{}", encode_base91(&wrapped));
                let envelope_len = channel_app_data_envelope_len(1 + wrapped.len(), node_name);
                return prepared_msg(
                    promoted,
                    sender,
                    false,
                    envelope_len,
                    MAXIMUM_CHANNEL_DATA_BYTES,
                );
            }
        }
        return prepared_msg(
            trimmed.to_owned(),
            sender,
            true,
            trimmed.len(),
            max_channel_text_bytes(node_name),
        );
    }

    if let Some((canonical, raw)) = parse_channel_mesh_seq(text) {
        if !force_group_text && firmware_version >= CHANNEL_DATA_MIN_FIRMWARE_VERSION {
            let cleaned_name = clean_mesh_seq_name(node_name);
            let envelope_len = channel_app_data_envelope_len(5 + raw.len(), &cleaned_name);
            return prepared_msg(
                canonical,
                Some(cleaned_name),
                false,
                envelope_len,
                MAXIMUM_CHANNEL_DATA_BYTES,
            );
        }
        let max = max_channel_text_bytes(node_name);
        if canonical.len() > max
            && !force_group_text
            && firmware_version < CHANNEL_DATA_MIN_FIRMWARE_VERSION
        {
            return Err(ChannelMessagePreflightError::ChannelDataUnsupported);
        }
        let wire_len = canonical.len();
        return prepared_msg(canonical, None, true, wire_len, max);
    }

    prepared_msg(
        text.to_owned(),
        None,
        true,
        text.len(),
        max_channel_text_bytes(node_name),
    )
}

struct LsbBitReader<'a> {
    bytes: &'a [u8],
    pos: usize,
}

impl<'a> LsbBitReader<'a> {
    fn read(&mut self, bits: u32) -> Option<u32> {
        let end = self.pos.checked_add(bits as usize)?;
        if end > self.bytes.len().checked_mul(8)? {
            return None;
        }
        let mut val = 0u32;
        for shift in 0..bits {
            let bit = (self.bytes[self.pos / 8] >> (self.pos % 8)) & 1;
            val |= u32::from(bit) << shift;
            self.pos += 1;
        }
        Some(val)
    }
}

#[derive(Default)]
struct LsbBitWriter {
    bytes: Vec<u8>,
    pos: usize,
}

impl LsbBitWriter {
    fn write(&mut self, val: u32, bits: u32) {
        for shift in 0..bits {
            if self.pos.is_multiple_of(8) {
                self.bytes.push(0);
            }
            let bit = ((val >> shift) & 1) as u8;
            let idx = self.pos / 8;
            self.bytes[idx] |= bit << (self.pos % 8);
            self.pos += 1;
        }
    }

    fn compact(&mut self, mut val: usize) {
        match val {
            0..=3 => {
                self.write(0, 1);
                self.write(val as u32, 2);
            }
            4..=19 => {
                self.write(1, 2);
                self.write((val - 4) as u32, 4);
            }
            20..=275 => {
                self.write(3, 3);
                self.write((val - 20) as u32, 8);
            }
            _ => {
                self.write(7, 3);
                loop {
                    let mut byte = (val & 0x7F) as u32;
                    val >>= 7;
                    if val != 0 {
                        byte |= 0x80;
                    }
                    self.write(byte, 8);
                    if val == 0 {
                        break;
                    }
                }
            }
        }
    }
}

fn read_v3_mco_image_dimensions(reader: &mut LsbBitReader<'_>) -> Option<(u32, u32)> {
    match reader.read(2)? {
        0 => {
            let side = reader.read(6)? + 1;
            Some((side, side))
        }
        1 => {
            let (w, h) = (reader.read(5)? + 1, reader.read(5)? + 1);
            (w != h).then_some((w, h))
        }
        2 => {
            let (w, h) = (reader.read(6)? + 1, reader.read(6)? + 1);
            (w != h && (w > 32 || h > 32)).then_some((w, h))
        }
        _ => {
            let rect = reader.read(1)? != 0;
            let w = reader.read(8)? + 1;
            let h = if rect { reader.read(8)? + 1 } else { w };
            let valid = if rect {
                w != h && (w > 64 || h > 64)
            } else {
                w > 64
            };
            valid.then_some((w, h))
        }
    }
}

fn wrap_v3_mco_image_body(body: &[u8]) -> Option<Vec<u8>> {
    if body.len() < 3 {
        return None;
    }
    let header = body[1];
    let profile = u32::from(header & 0x0F);
    let has_transparent = (header & 0x80) != 0;
    let mut reader = LsbBitReader {
        bytes: body,
        pos: 16,
    };
    let (width, height) = read_v3_mco_image_dimensions(&mut reader)?;

    let mut w = LsbBitWriter::default();
    w.write(1, 2);
    w.write(profile, 4);
    if width == height && width <= 64 {
        w.write(0, 2);
        w.write(width - 1, 6);
    } else if width.max(height) <= 32 {
        w.write(1, 2);
        w.write(width - 1, 5);
        w.write(height - 1, 5);
    } else if width.max(height) <= 64 {
        w.write(2, 2);
        w.write(width - 1, 6);
        w.write(height - 1, 6);
    } else {
        w.write(3, 2);
        w.write(u32::from(width != height), 1);
        w.write(width - 1, 8);
        if width != height {
            w.write(height - 1, 8);
        }
    }
    w.write(u32::from(has_transparent), 1);
    if has_transparent {
        w.write(0, 1);
    }
    w.write(15, 4);
    w.write(14, 4);
    for size in [width, height] {
        let margin = size.div_ceil(8).clamp(1, 16);
        let bits = (u32::BITS - (size + 2 * margin - 1).leading_zeros()).max(1);
        w.write(margin, bits);
    }
    w.write(u32::from(header >> 4), 4);
    w.compact(body.len() - 2);
    for &b in &body[2..] {
        w.write(u32::from(b), 8);
    }
    w.write(0, 4);

    let mut out = Vec::with_capacity(1 + w.bytes.len());
    out.push(body[0]);
    out.extend_from_slice(&w.bytes);
    Some(out)
}

pub const fn datagram_match_window(anchor: u32) -> RangeInclusive<u32> {
    anchor.saturating_sub(DATAGRAM_MATCH_WINDOW_SECONDS)
        ..=anchor.saturating_add(DATAGRAM_MATCH_WINDOW_SECONDS)
}

const fn varint_len(mut n: usize) -> usize {
    let mut len = 1;
    while n >= 0x80 {
        n >>= 7;
        len += 1;
    }
    len
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ChannelAppDataEnvelope {
    pub sender_name: String,
    pub app_payload: Vec<u8>,
}

pub const fn channel_app_data_envelope_framed_len(
    app_payload_len: usize,
    sender_name_len: usize,
) -> usize {
    varint_len(sender_name_len)
        .saturating_add(sender_name_len)
        .saturating_add(app_payload_len)
}

const fn channel_app_data_envelope_len(app_payload_len: usize, sender_name: &str) -> usize {
    channel_app_data_envelope_framed_len(app_payload_len, sender_name.len())
}

pub fn decode_channel_app_data_envelope(raw: &[u8]) -> Option<(String, &[u8])> {
    let (mut name_len, mut shift, mut pos) = (0usize, 0u32, 0usize);
    loop {
        let &byte = raw.get(pos)?;
        pos += 1;
        let payload = usize::from(byte) & 0x7F;
        if shift > 0 && (byte & 0x80) == 0 && payload == 0 {
            return None;
        }
        name_len = name_len.checked_add(payload.checked_shl(shift)?)?;
        if (byte & 0x80) == 0 {
            break;
        }
        shift = shift.checked_add(7)?;
        if shift >= 28 {
            return None;
        }
    }
    let name_end = pos.checked_add(name_len)?;
    if name_end >= raw.len() {
        return None;
    }
    let sender = std::str::from_utf8(raw.get(pos..name_end)?)
        .ok()?
        .to_owned();
    Some((sender, raw.get(name_end..)?))
}

pub fn encode_channel_app_data_envelope(app_payload: &[u8], sender_name: &str) -> Vec<u8> {
    let nb = sender_name.as_bytes();
    let mut out = Vec::with_capacity(5 + nb.len() + app_payload.len());
    let mut rem = nb.len();
    loop {
        let mut byte = (rem & 0x7F) as u8;
        rem >>= 7;
        if rem != 0 {
            byte |= 0x80;
        }
        out.push(byte);
        if rem == 0 {
            break;
        }
    }
    out.extend_from_slice(nb);
    out.extend_from_slice(app_payload);
    out
}

pub fn is_mco_image_text(text: &str) -> bool {
    parse_mco_image_prefix(text).is_some()
}

pub fn is_mco_image_channel_data_text(text: &str) -> bool {
    parse_mco_image_prefix(text).is_some_and(|(v, _)| v == 4)
}

pub fn mco_image_app_payload_from_text(text: &str) -> Option<Vec<u8>> {
    let (v, body) = parse_mco_image_prefix(text)?;
    let decoded = decode_base91(body).ok().filter(|d| !d.is_empty())?;
    if v == 4 {
        let mut out = Vec::with_capacity(1 + decoded.len());
        out.push(0x14);
        out.extend_from_slice(&decoded);
        return Some(out);
    }
    (decoded[0] == (0x10 | v)).then_some(decoded)
}

pub fn mco_image_data_field(text: &str, sender_name: &str) -> Option<Vec<u8>> {
    Some(encode_channel_app_data_envelope(
        &mco_image_app_payload_from_text(text)?,
        sender_name,
    ))
}

fn clean_mesh_seq_scalars(text: &str, max_code_points: usize) -> String {
    let (mut chars, mut space) = (Vec::with_capacity(text.len()), false);
    for ch in text.chars() {
        let cp = ch as u32;
        if is_msg_space(cp) {
            space |= !chars.is_empty();
        } else if !is_msg_dropped(cp) {
            if mem::take(&mut space) {
                chars.push(' ');
            }
            chars.push(ch);
        }
    }
    trim_edges(&mut chars);
    chars.truncate(max_code_points);
    trim_edges(&mut chars);
    chars.into_iter().collect()
}

pub fn clean_mesh_seq_name(name: &str) -> String {
    clean_mesh_seq_scalars(name, 32)
}

pub fn clean_mesh_seq_message(bytes: &[u8]) -> Option<String> {
    let cleaned = clean_mesh_seq_scalars(&String::from_utf8_lossy(bytes), 40);
    (!cleaned.is_empty()).then_some(cleaned)
}

pub fn clean_mesh_seq_text(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    for ch in text.chars() {
        let cp = ch as u32;
        if matches!(cp, 0x201C..=0x201F | 0x2033 | 0x02BA) {
            out.push('"');
        } else if cp == 0x2026 {
            out.push_str("...");
        } else if !is_dropped_text_scalar(cp) {
            out.push(ch);
        }
    }
    out
}

pub fn mesh_seq_raw_payload_from_text(text: &str) -> Option<Vec<u8>> {
    parse_sq1_body(strip_sq1_body(text)?).map(|(_, raw)| raw)
}

pub fn mesh_seq_data_field(text: &str, sender_name: &str, send_time: u32) -> Option<Vec<u8>> {
    let raw = mesh_seq_raw_payload_from_text(text)?;
    let mut payload = Vec::with_capacity(5 + raw.len());
    payload.push(0x44);
    payload.extend_from_slice(&send_time.to_le_bytes());
    payload.extend_from_slice(&raw);
    Some(encode_channel_app_data_envelope(&payload, sender_name))
}

#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum MessageTransport {
    #[default]
    Text = 0,
    ChannelDataMcoImage = 1,
    ChannelDataMeshSeq = 2,
}

impl MessageTransport {
    pub const fn as_i64(self) -> i64 {
        self as u8 as i64
    }

    pub const fn from_i64(raw: i64) -> Self {
        match raw {
            1 => Self::ChannelDataMcoImage,
            2 => Self::ChannelDataMeshSeq,
            _ => Self::Text,
        }
    }

    pub fn resolve(
        transport_raw_value: Option<u8>,
        channel_index: Option<u8>,
        is_outgoing: bool,
        text: &str,
        sender_timestamp: Option<u32>,
        sender_node_name: Option<&str>,
        deduplication_key: Option<&str>,
    ) -> Self {
        match transport_raw_value {
            Some(raw) => Self::from_i64(i64::from(raw)),
            None => Self::infer(
                channel_index,
                is_outgoing,
                text,
                sender_timestamp,
                sender_node_name,
                deduplication_key,
            ),
        }
    }

    pub fn infer(
        channel_index: Option<u8>,
        is_outgoing: bool,
        text: &str,
        sender_timestamp: Option<u32>,
        sender_node_name: Option<&str>,
        deduplication_key: Option<&str>,
    ) -> Self {
        let Some(ch) = channel_index else {
            return Self::Text;
        };
        if is_mco_image_text(text) {
            let is_datagram = if is_outgoing {
                is_mco_image_channel_data_text(text)
            } else {
                sender_timestamp == Some(0)
                    && deduplication_key
                        != Some(
                            content_based_dedup_key(None, Some(ch), sender_node_name, 0, text)
                                .as_str(),
                        )
            };
            if is_datagram {
                return Self::ChannelDataMcoImage;
            }
            return Self::Text;
        }
        let is_mesh_seq = if is_outgoing {
            sender_node_name.is_some() && mesh_seq_raw_payload_from_text(text).is_some()
        } else {
            deduplication_key.is_some_and(|k| k.starts_with(&format!("ch-{ch}-sq1-")))
                && mesh_seq_raw_payload_from_text(text).is_some()
        };
        if is_mesh_seq {
            Self::ChannelDataMeshSeq
        } else {
            Self::Text
        }
    }
}

pub fn classify_channel_datagram_for_transport(
    transport: MessageTransport,
    text: &str,
    timestamp: u32,
    sender_timestamp: Option<u32>,
    sender_node_name: Option<&str>,
) -> Option<(u16, Vec<u8>)> {
    match transport {
        MessageTransport::Text => None,
        MessageTransport::ChannelDataMcoImage => {
            let sender = sender_node_name.filter(|s| !s.is_empty())?;
            Some((MCO_IMAGE_APP_DATA_TYPE, mco_image_data_field(text, sender)?))
        }
        MessageTransport::ChannelDataMeshSeq => {
            let sender = sender_node_name?;
            Some((
                MESH_SEQ_APP_DATA_TYPE,
                mesh_seq_data_field(text, sender, sender_timestamp.unwrap_or(timestamp))?,
            ))
        }
    }
}

fn parse_mco_image_prefix(text: &str) -> Option<(u8, &str)> {
    let (digits, body) = text.trim().strip_prefix("im")?.split_once(':')?;
    if digits.is_empty() || digits.len() > 2 || !digits.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let v = digits.parse::<u8>().ok()?;
    (v <= 0x0F && is_base91_text(body)).then_some((v, body))
}

fn prefix_len(s: &str, pred: impl Fn(u32) -> bool) -> usize {
    s.chars()
        .take_while(|c| pred(*c as u32))
        .map(char::len_utf8)
        .sum()
}

pub fn prose_excluding_sequences(raw: &str) -> Option<Cow<'_, str>> {
    if !raw.contains(SQ1) {
        return Some(Cow::Borrowed(raw));
    }
    let matches = find_mesh_seq_spans(raw);
    if matches.is_empty() {
        return Some(Cow::Borrowed(raw));
    }
    let prose = build_prose_text(raw, &matches);
    (!prose.is_empty()).then_some(Cow::Owned(prose))
}

pub fn find_mesh_seq_spans(text: &str) -> Vec<(usize, usize)> {
    let (mut matches, mut cur) = (Vec::new(), 0usize);
    while cur < text.len() {
        cur += prefix_len(&text[cur..], is_token_whitespace_scalar);
        if cur >= text.len() {
            break;
        }
        let tok_start = cur;
        cur += prefix_len(&text[cur..], |cp| !is_token_whitespace_scalar(cp));
        let start = tok_start + prefix_len(&text[tok_start..cur], is_invisible_dropped_scalar);
        if !text[start..cur].starts_with(SQ1) {
            continue;
        }
        let body = start + SQ1.len();
        if body >= cur {
            continue;
        }
        if parse_sq1_body(&text[body..cur]).is_some() {
            matches.push((start, cur));
            continue;
        }
        let vis_end = cur
            - text[body..cur]
                .chars()
                .rev()
                .take_while(|c| is_invisible_dropped_scalar(*c as u32))
                .map(char::len_utf8)
                .sum::<usize>();
        if let Some(last) = text[body..vis_end].chars().next_back()
            && TRAILING_PUNCT.contains(&last)
            && vis_end - last.len_utf8() > body
            && parse_sq1_body(&text[body..vis_end - last.len_utf8()]).is_some()
        {
            matches.push((start, vis_end - last.len_utf8()));
        }
    }
    matches
}

fn read_varint(bytes: &[u8], cur: &mut usize, limit: usize) -> Option<usize> {
    let first = *bytes.get(*cur)?;
    *cur += 1;
    if (first & 0x80) == 0 {
        return (*cur <= limit).then_some(usize::from(first));
    }
    let second = *bytes.get(*cur)?;
    *cur += 1;
    (*cur <= limit && (second & 0x80) == 0)
        .then_some(usize::from(first & 0x7F) | (usize::from(second) << 7))
}

fn skip_drum_mask(bytes: &[u8], cur: usize, byte_count: usize, limit: usize) -> Option<usize> {
    usize::try_from(bytes.get(cur)?.count_ones())
        .ok()?
        .checked_mul(byte_count)?
        .checked_add(cur + 1)
        .filter(|&n| n <= limit)
}

fn read_voice_max_step(
    bytes: &[u8],
    cur: &mut usize,
    limit: usize,
    total: &mut usize,
) -> Option<usize> {
    if cur.checked_add(3)? > limit || bytes[*cur] > 99 {
        return None;
    }
    *cur += 2;
    let len = read_varint(bytes, cur, limit)?;
    let end = cur.checked_add(len)?;
    if end > limit {
        return None;
    }
    let (mut steps, mut j) = (Vec::new(), *cur);
    while j < end {
        let (code, dur) = (bytes[j] >> 3, usize::from(bytes[j] & 7));
        j += 1;
        if code == 30 {
            let y = *bytes.get(j)?;
            j += 1;
            let (count, dist) = if (y & 0x80) != 0 {
                let z = *bytes.get(j)?;
                j += 1;
                (
                    ((dur << 6) | (usize::from(y >> 1) & 63)) + 2,
                    ((usize::from(y & 1) << 8) | usize::from(z)) + 1,
                )
            } else {
                (
                    ((dur << 1) | usize::from((y >> 6) & 1)) + 2,
                    usize::from(y & 63) + 1,
                )
            };
            let from = steps.len().checked_sub(dist)?;
            *total = total.checked_add(count)?;
            if j > end || steps.len().saturating_add(count) > 65_535 || *total > 65_535 {
                return None;
            }
            for q in 0..count {
                steps.push(steps[from + q]);
            }
        } else {
            *total = total.checked_add(1)?;
            if steps.len() >= 65_535 || *total > 65_535 {
                return None;
            }
            steps.push(DUR[dur]);
        }
    }
    *cur = end;
    Some(steps.into_iter().sum())
}

pub fn is_valid_v4_song(bytes: &[u8]) -> bool {
    if bytes.len() < 3 {
        return false;
    }
    let (rev, spq, bpm, parts) = (
        bytes[0] >> 4,
        u16::from(bytes[0] & 0x0F),
        u16::from(bytes[1]) + 40,
        bytes[2],
    );
    if rev != 4 || spq == 0 {
        return false;
    }
    let mut cur = 3usize;
    let bar_steps = if (parts & 0x08) != 0 {
        let Some(&b) = bytes.get(cur).filter(|&&b| b != 0) else {
            return false;
        };
        cur += 1;
        usize::from(b)
    } else {
        usize::from(spq) * 4
    };
    let Some(pat_steps) = bar_steps.checked_mul(usize::from((parts >> 5) & 3) + 1) else {
        return false;
    };
    let (mut total, mut max_steps) = (0usize, 0usize);
    for v in 0..2 {
        if (parts & (1 << v)) != 0 {
            let Some(s) = read_voice_max_step(bytes, &mut cur, bytes.len(), &mut total) else {
                return false;
            };
            max_steps = max_steps.max(s);
        }
    }
    let (has_drums, byte_count) = ((parts & 0x04) != 0, pat_steps.div_ceil(8));
    if has_drums {
        let Some(next) = skip_drum_mask(bytes, cur, byte_count, bytes.len()) else {
            return false;
        };
        cur = next;
    }
    let mut order_len = 0usize;
    if (parts & 0x10) != 0 {
        let mut seen = [false; 11];
        while cur < bytes.len() {
            if cur + 2 > bytes.len() {
                return false;
            }
            let kind = bytes[cur];
            cur += 1;
            if (1..=10).contains(&kind) && mem::replace(&mut seen[kind as usize], true) {
                return false;
            }
            let Some(end) = read_varint(bytes, &mut cur, bytes.len())
                .and_then(|l| cur.checked_add(l))
                .filter(|&e| e <= bytes.len())
            else {
                return false;
            };
            if end > cur && kind == 1 {
                let extra = usize::from(bytes[cur]);
                if extra >= 8 {
                    return false;
                }
                let mut bc = cur + 1;
                for _ in 0..extra {
                    let Some(next) = skip_drum_mask(bytes, bc, byte_count, end) else {
                        return false;
                    };
                    bc = next;
                }
                while bc < end {
                    order_len = order_len.saturating_add(usize::from(bytes[bc] & 31) + 1);
                    bc += 1;
                }
            } else if end > cur && kind == 2 {
                let (mask, mut bc) = (bytes[cur], cur + 1);
                for k in 0..8 {
                    if (mask & (1 << k)) != 0 {
                        let Some(s) = read_voice_max_step(bytes, &mut bc, end, &mut total) else {
                            return false;
                        };
                        max_steps = max_steps.max(s);
                    }
                }
            } else if end > cur && kind == 4 {
                let mut bc = cur;
                while bc < end {
                    let Some(next) = skip_drum_mask(bytes, bc + 1, byte_count, end) else {
                        return false;
                    };
                    bc = next;
                }
            }
            cur = end;
        }
    } else if cur < bytes.len() {
        return false;
    }
    let drum_steps = if order_len > 0 {
        order_len * bar_steps
    } else {
        pat_steps
    };
    let total_steps = if has_drums {
        max_steps.max(drum_steps)
    } else {
        max_steps
    };
    total_steps > 0 && (total_steps as f64) * 60.0 / f64::from(bpm) / f64::from(spq) <= 600.0
}

fn build_prose_text(text: &str, matches: &[(usize, usize)]) -> String {
    let (mut raw, mut cur) = (String::with_capacity(text.len()), 0usize);
    for &(s, e) in matches {
        raw.push_str(&text[cur..s]);
        cur = e;
    }
    raw.push_str(&text[cur..]);
    let trimmed = raw.trim_matches(|c: char| is_dropped_text_scalar(c as u32));
    let (mut norm, mut ws) = (String::with_capacity(trimmed.len()), false);
    for ch in trimmed.chars() {
        let cp = ch as u32;
        if is_invisible_dropped_scalar(cp) {
            continue;
        }
        if is_token_whitespace_scalar(cp) && cp != 0x000A && cp != 0x000D {
            if !mem::replace(&mut ws, true) {
                norm.push(ch);
            }
        } else {
            norm.push(ch);
            ws = false;
        }
    }
    let out = norm
        .trim_matches(|c: char| is_dropped_text_scalar(c as u32))
        .to_owned();
    if let &[(.., end)] = matches {
        let mut chars = out.chars();
        if let Some(sole) = chars.next()
            && chars.next().is_none()
            && TRAILING_PUNCT.contains(&sole)
            && text[end..].starts_with(sole)
            && text[end..]
                .chars()
                .skip(1)
                .all(|c| is_dropped_text_scalar(c as u32))
        {
            return String::new();
        }
    }
    out
}

const fn is_token_whitespace_scalar(cp: u32) -> bool {
    is_msg_space(cp) || is_msg_trim(cp) || cp == 0x0085
}

const fn is_invisible_dropped_scalar(cp: u32) -> bool {
    matches!(cp, 0x001C..=0x001F | 0x200B..=0x200D | 0x2060 | 0xFEFF)
}

const fn is_dropped_text_scalar(cp: u32) -> bool {
    is_token_whitespace_scalar(cp) || is_invisible_dropped_scalar(cp)
}

const fn is_msg_space(cp: u32) -> bool {
    matches!(cp, 0x0009..=0x000D | 0x0020 | 0x2028 | 0x2029)
}

const fn is_msg_trim(cp: u32) -> bool {
    matches!(
        cp,
        0x0020 | 0x00A0 | 0x1680 | 0x2000..=0x200A | 0x202F | 0x205F | 0x3000
    )
}

const fn is_msg_dropped(cp: u32) -> bool {
    matches!(cp, 0x0000..=0x001F | 0x007F..=0x009F | 0x061C | 0x200E | 0x200F | 0x202A..=0x202E | 0x2066..=0x2069 | 0xFEFF)
}

fn trim_edges(chars: &mut Vec<char>) {
    match chars.iter().position(|&c| !is_msg_trim(c as u32)) {
        Some(s) => drop(chars.drain(..s)),
        None => chars.clear(),
    }
    while chars.last().is_some_and(|&c| is_msg_trim(c as u32)) {
        chars.pop();
    }
}
