use crate::media::{
    MAXIMUM_CHANNEL_DATA_BYTES, channel_app_data_envelope_framed_len,
    max_composed_channel_text_bytes,
};

use super::{
    McoImageChannelDraft, McoImageContent, McoImageError, decode_for_channel, parse_prefix, v4,
};

const V3_VERSION: u8 = 3;
const V4_VERSION: u8 = 4;
const MAXIMUM_INSPECTABLE_BODY_CHARS: usize = 240;
const BASE91_PAIR_CHARS: usize = 2;
const BASE91_MINIMUM_PAIR_BITS: usize = 13;
const BITS_PER_BYTE: usize = 8;
const V4_SUBTYPE_HEADER_BYTES: usize = 1;

pub fn evaluate_channel_draft(
    text: &str,
    sender_name_byte_count: u32,
    supports_channel_data: Option<bool>,
) -> Option<McoImageChannelDraft> {
    let (trimmed, version, body) = parse_prefix(text)?;
    if version != V3_VERSION && version != V4_VERSION {
        return Some(McoImageChannelDraft::Unsupported);
    }

    let sender_len = sender_name_byte_count as usize;
    let max_channel_data_bytes = u32::try_from(MAXIMUM_CHANNEL_DATA_BYTES).unwrap_or(u32::MAX);
    let max_channel_text_bytes =
        u32::try_from(max_composed_channel_text_bytes(sender_len)).unwrap_or(u32::MAX);
    let body_char_count = body.len();
    if body_char_count > MAXIMUM_INSPECTABLE_BODY_CHARS {
        return Some(evaluate_oversized(
            version,
            trimmed.len(),
            body_char_count,
            sender_len,
            supports_channel_data,
            max_channel_data_bytes,
            max_channel_text_bytes,
        ));
    }

    let (content, raw_payload) = match decode_for_channel(version, trimmed) {
        Ok(decoded) => decoded,
        Err(McoImageError::Unsupported) => return Some(McoImageChannelDraft::Unsupported),
        Err(McoImageError::Damaged) => return Some(McoImageChannelDraft::Damaged),
    };

    if version == V4_VERSION {
        if supports_channel_data == Some(false) {
            return Some(McoImageChannelDraft::RequiresChannelDataFirmware {
                content: Some(content),
            });
        }
        let wire_bytes = channel_app_data_envelope_framed_len(raw_payload.len(), sender_len);
        return Some(McoImageChannelDraft::Datagram {
            content,
            byte_count: u32::try_from(wire_bytes).unwrap_or(u32::MAX),
            max_bytes: max_channel_data_bytes,
        });
    }

    if supports_channel_data == Some(true)
        && let McoImageContent::Raster { ref image } = content
    {
        let wrapped_body = v4::wrap_v3_body_decoded(&raw_payload[1..], image);
        let wire_bytes = channel_app_data_envelope_framed_len(
            V4_SUBTYPE_HEADER_BYTES + wrapped_body.len(),
            sender_len,
        );
        return Some(McoImageChannelDraft::Datagram {
            content,
            byte_count: u32::try_from(wire_bytes).unwrap_or(u32::MAX),
            max_bytes: max_channel_data_bytes,
        });
    }

    Some(McoImageChannelDraft::GroupText {
        content,
        byte_count: u32::try_from(trimmed.len()).unwrap_or(u32::MAX),
        max_bytes: max_channel_text_bytes,
    })
}

fn evaluate_oversized(
    version: u8,
    trimmed_utf8_count: usize,
    body_char_count: usize,
    sender_name_byte_count: usize,
    supports_channel_data: Option<bool>,
    max_channel_data_bytes: u32,
    max_channel_text_bytes: u32,
) -> McoImageChannelDraft {
    if version == V4_VERSION && supports_channel_data == Some(false) {
        return McoImageChannelDraft::RequiresChannelDataFirmware { content: None };
    }
    if version == V3_VERSION && supports_channel_data != Some(true) {
        return McoImageChannelDraft::Oversized {
            byte_count: u32::try_from(trimmed_utf8_count).unwrap_or(u32::MAX),
            max_bytes: max_channel_text_bytes,
        };
    }
    let pairs = body_char_count / BASE91_PAIR_CHARS;
    let lower_bound_bytes = pairs
        .checked_mul(BASE91_MINIMUM_PAIR_BITS)
        .map(|bits| bits / BITS_PER_BYTE)
        .unwrap_or(usize::MAX);
    let payload_lower_bound = if version == V4_VERSION {
        lower_bound_bytes.saturating_add(V4_SUBTYPE_HEADER_BYTES)
    } else {
        lower_bound_bytes
    };
    let wire_lower_bound =
        channel_app_data_envelope_framed_len(payload_lower_bound, sender_name_byte_count);
    McoImageChannelDraft::Oversized {
        byte_count: u32::try_from(wire_lower_bound).unwrap_or(u32::MAX),
        max_bytes: max_channel_data_bytes,
    }
}
