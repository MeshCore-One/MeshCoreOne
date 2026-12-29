use std::ops::RangeInclusive;

use crate::dedup::content_hash_prefix_upper;
pub use meshcore::protocol_limits::{
    MAX_CHANNEL_TEXT_BYTES_FALLBACK, MAX_USABLE_NAME_BYTES, MAXIMUM_CHANNEL_DATA_BYTES,
    max_channel_text_bytes,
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

const BASE91_PAIR_CHARS: usize = 2;
const BASE91_MINIMUM_PAIR_BITS: usize = 13;
const BITS_PER_BYTE: usize = 8;

pub const fn base91_decoded_len_lower_bound(encoded_char_count: usize) -> usize {
    let pairs = encoded_char_count / BASE91_PAIR_CHARS;
    match pairs.checked_mul(BASE91_MINIMUM_PAIR_BITS) {
        Some(bits) => bits / BITS_PER_BYTE,
        None => usize::MAX,
    }
}

pub use crate::mcoimg::{
    MCO_IMAGE_APP_DATA_TYPE, is_mco_image_channel_data_text, is_mco_image_text,
    mco_image_app_payload_from_text, mco_image_data_field,
};
pub use crate::meshseq::{
    clean_mesh_seq_message, clean_mesh_seq_name, clean_mesh_seq_text, mesh_seq_data_field,
    parse_channel_mesh_seq, prose_excluding_sequences, trim_mesh_seq_text_edges,
};
pub const MESH_SEQ_APP_DATA_TYPE: u16 = 0x0180;
pub const CHANNEL_DATA_MIN_FIRMWARE_VERSION: u8 = 11;
pub const DATAGRAM_MATCH_WINDOW_SECONDS: u32 = 300;
const RF_HEADER_BYTES: usize = 1;
const TRANSPORT_FLOOD_CODE_BYTES: usize = 4;
const RF_PATH_LEN_BYTES: usize = 1;
const ONE_HOP_HASH_BYTES: usize = 1;
const CHANNEL_HASH_BYTES: usize = 1;
const REGIONAL_1HOP_GRP_TXT_ENVELOPE_BYTES: usize = RF_HEADER_BYTES
    + TRANSPORT_FLOOD_CODE_BYTES
    + RF_PATH_LEN_BYTES
    + ONE_HOP_HASH_BYTES
    + CHANNEL_HASH_BYTES
    + meshcore::MAC_LEN;
const GRP_TXT_TIMESTAMP_BYTES: usize = 4;
const GRP_TXT_TYPE_BYTES: usize = 1;
const GRP_TXT_PLAINTEXT_HEADER_BYTES: usize = GRP_TXT_TIMESTAMP_BYTES + GRP_TXT_TYPE_BYTES;
pub const MAX_COMPOSED_CHANNEL_TEXT_BYTES: usize = ((meshcore::LEGACY_MAX_FRAME_PAYLOAD_LEN
    - meshcore::LOG_RX_DATA_HEADER_LEN
    - REGIONAL_1HOP_GRP_TXT_ENVELOPE_BYTES)
    / meshcore::AES_BLOCK_LEN)
    * meshcore::AES_BLOCK_LEN
    - GRP_TXT_PLAINTEXT_HEADER_BYTES;
const _: () = assert!(MAX_COMPOSED_CHANNEL_TEXT_BYTES == 139);
pub const CHANNEL_SENDER_PREFIX_SEPARATOR_UTF8_BYTES: usize = 2;
pub const MAX_COMPOSED_CHANNEL_TEXT_BYTES_FALLBACK: usize =
    max_composed_channel_text_bytes(MAX_USABLE_NAME_BYTES);

pub const fn max_composed_channel_text_bytes(sender_name_byte_count: usize) -> usize {
    let clamped = if sender_name_byte_count > MAX_USABLE_NAME_BYTES {
        MAX_USABLE_NAME_BYTES
    } else {
        sender_name_byte_count
    };
    MAX_COMPOSED_CHANNEL_TEXT_BYTES
        .saturating_sub(clamped.saturating_add(CHANNEL_SENDER_PREFIX_SEPARATOR_UTF8_BYTES))
}

pub fn max_composed_channel_text_bytes_for_name(node_name: &str) -> usize {
    let wire_name_len = meshcore::utf8_prefix(node_name, MAX_USABLE_NAME_BYTES).len();
    max_composed_channel_text_bytes(wire_name_len)
}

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

enum OutgoingMediaKind {
    ImageV4 { canonical: String, body: Vec<u8> },
    ImageV3 { canonical: String, body: Vec<u8> },
    MeshSeq { canonical: String, raw: Vec<u8> },
    PlainText,
}

fn classify_outgoing_media(text: &str) -> Result<OutgoingMediaKind, ChannelMessagePreflightError> {
    if let Some((trimmed, version, body_b91)) = crate::mcoimg::parse_prefix(text) {
        let decoded = decode_base91(body_b91)
            .ok()
            .filter(|d| !d.is_empty())
            .ok_or(ChannelMessagePreflightError::InvalidDatagramPayload)?;
        return match version {
            4 => Ok(OutgoingMediaKind::ImageV4 {
                canonical: trimmed.to_owned(),
                body: decoded,
            }),
            3 if decoded[0] == crate::mcoimg::V3_SUBTYPE => Ok(OutgoingMediaKind::ImageV3 {
                canonical: trimmed.to_owned(),
                body: decoded[1..].to_vec(),
            }),
            _ => Err(ChannelMessagePreflightError::InvalidDatagramPayload),
        };
    }
    if let Some((canonical, raw)) = parse_channel_mesh_seq(text) {
        return Ok(OutgoingMediaKind::MeshSeq { canonical, raw });
    }
    Ok(OutgoingMediaKind::PlainText)
}

fn prepare_v4_datagram(
    canonical: String,
    app_payload_len: usize,
    node_name: &str,
) -> Result<PreparedChannelMessage, ChannelMessagePreflightError> {
    if node_name.is_empty() {
        return Err(ChannelMessagePreflightError::InvalidDatagramPayload);
    }
    let envelope_len = channel_app_data_envelope_len(app_payload_len, node_name);
    prepared_msg(
        canonical,
        Some(node_name.to_owned()),
        false,
        envelope_len,
        MAXIMUM_CHANNEL_DATA_BYTES,
    )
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
        MAX_COMPOSED_CHANNEL_TEXT_BYTES_FALLBACK,
    )
}

pub fn prepare_channel_message(
    text: &str,
    node_name: &str,
    firmware_version: u8,
    force_group_text: bool,
) -> Result<PreparedChannelMessage, ChannelMessagePreflightError> {
    let max_text_bytes = max_composed_channel_text_bytes_for_name(node_name);
    let can_send_datagram =
        !force_group_text && firmware_version >= CHANNEL_DATA_MIN_FIRMWARE_VERSION;
    let sender = (!node_name.is_empty()).then(|| node_name.to_owned());

    match classify_outgoing_media(text)? {
        OutgoingMediaKind::ImageV4 { canonical, body } => {
            if !force_group_text && firmware_version < CHANNEL_DATA_MIN_FIRMWARE_VERSION {
                return Err(ChannelMessagePreflightError::ChannelDataUnsupported);
            }
            crate::mcoimg::decode_v4_body(&body)
                .map_err(|_| ChannelMessagePreflightError::InvalidDatagramPayload)?;
            if !force_group_text {
                return prepare_v4_datagram(canonical, 1 + body.len(), node_name);
            }
            let wire_len = canonical.len();
            prepared_msg(canonical, sender, true, wire_len, max_text_bytes)
        }
        OutgoingMediaKind::ImageV3 { canonical, body } => {
            if can_send_datagram {
                let wrapped = crate::mcoimg::wrap_v3_body(&body)
                    .map_err(|_| ChannelMessagePreflightError::InvalidDatagramPayload)?;
                let promoted = format!("im4:{}", encode_base91(&wrapped));
                return prepare_v4_datagram(promoted, 1 + wrapped.len(), node_name);
            }
            crate::mcoimg::decode_v3_body(&body)
                .map_err(|_| ChannelMessagePreflightError::InvalidDatagramPayload)?;
            let wire_len = canonical.len();
            prepared_msg(canonical, sender, true, wire_len, max_text_bytes)
        }
        OutgoingMediaKind::MeshSeq { canonical, raw } => {
            if can_send_datagram {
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
            let wire_len = canonical.len();
            if wire_len > max_text_bytes && !force_group_text {
                return Err(ChannelMessagePreflightError::ChannelDataUnsupported);
            }
            prepared_msg(canonical, None, true, wire_len, max_text_bytes)
        }
        OutgoingMediaKind::PlainText => {
            prepared_msg(text.to_owned(), None, true, text.len(), max_text_bytes)
        }
    }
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
                let legacy_plain_zero_ts_key = format!(
                    "ch-{ch}-0-{}-{}",
                    sender_node_name.unwrap_or(""),
                    content_hash_prefix_upper(text),
                );
                sender_timestamp == Some(0)
                    && deduplication_key != Some(legacy_plain_zero_ts_key.as_str())
            };
            if is_datagram {
                return Self::ChannelDataMcoImage;
            }
            return Self::Text;
        }
        let is_mesh_seq = if is_outgoing {
            sender_node_name.is_some() && parse_channel_mesh_seq(text).is_some()
        } else {
            deduplication_key.is_some_and(|k| k.starts_with(&format!("ch-{ch}-sq1-")))
                && parse_channel_mesh_seq(text).is_some()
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

const SQ1_TRAILING_PUNCT: &[char] = &['.', ',', ')', '!', '?', ':', '"'];

fn is_syntactic_sq1_body(body: &str) -> bool {
    let mut cleaned_len = 0usize;
    for ch in body.chars() {
        let cp = ch as u32;
        if matches!(cp, 0x201C..=0x201F | 0x2033 | 0x02BA) {
            cleaned_len += 1;
        } else if cp == 0x2026 {
            cleaned_len += 3;
        } else if crate::meshseq::text::is_dropped_text_scalar(cp) {
            continue;
        } else if ch.is_ascii() && DECODE_TABLE[ch as usize] != INVALID_DIGIT {
            cleaned_len += 1;
        } else {
            return false;
        }
        if cleaned_len > crate::meshseq::MAXIMUM_INSPECTABLE_BODY_CHARS {
            return false;
        }
    }
    cleaned_len > 0
}

fn has_inline_mesh_seq_token(text: &str) -> bool {
    if !text.contains(crate::meshseq::TEXT_PREFIX) {
        return false;
    }
    let mut cur = 0usize;
    while cur < text.len() {
        cur += text[cur..]
            .chars()
            .take_while(|c| crate::meshseq::text::is_token_whitespace_scalar(*c as u32))
            .map(char::len_utf8)
            .sum::<usize>();
        if cur >= text.len() {
            break;
        }
        let tok_start = cur;
        cur += text[cur..]
            .chars()
            .take_while(|c| !crate::meshseq::text::is_token_whitespace_scalar(*c as u32))
            .map(char::len_utf8)
            .sum::<usize>();
        let start = tok_start
            + text[tok_start..cur]
                .chars()
                .take_while(|c| crate::meshseq::text::is_invisible_dropped_scalar(*c as u32))
                .map(char::len_utf8)
                .sum::<usize>();
        if !text[start..cur].starts_with(crate::meshseq::TEXT_PREFIX) {
            continue;
        }
        let body = start + crate::meshseq::TEXT_PREFIX.len();
        if body >= cur {
            continue;
        }
        if is_syntactic_sq1_body(&text[body..cur]) {
            return true;
        }
        let vis_end = cur
            - text[body..cur]
                .chars()
                .rev()
                .take_while(|c| crate::meshseq::text::is_invisible_dropped_scalar(*c as u32))
                .map(char::len_utf8)
                .sum::<usize>();
        if let Some(last) = text[body..vis_end].chars().next_back()
            && SQ1_TRAILING_PUNCT.contains(&last)
            && vis_end - last.len_utf8() > body
            && is_syntactic_sq1_body(&text[body..vis_end - last.len_utf8()])
        {
            return true;
        }
    }
    false
}

pub fn has_inline_media_text(text: &str) -> bool {
    is_mco_image_text(text) || has_inline_mesh_seq_token(text)
}
