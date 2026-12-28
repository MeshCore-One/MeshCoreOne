pub use crate::media::{MAX_COMPOSED_CHANNEL_TEXT_BYTES, max_composed_channel_text_bytes};
use crate::media::{MAXIMUM_CHANNEL_DATA_BYTES, channel_app_data_envelope_framed_len};

use super::chat::{MAXIMUM_INSPECTABLE_BODY_CHARS, MeshSeqPastedSummary, parse_pasted_summary};
use super::decoder::MeshSeqSummaryRecord;
use super::text::clean_mesh_seq_name;

const BASE91_PAIR_CHARS: usize = 2;
const BASE91_MINIMUM_PAIR_BITS: usize = 13;
const BITS_PER_BYTE: usize = 8;
const SEND_TIME_BYTES: usize = 4;
const FORMAT_HEADER_BYTES: usize = 1 + SEND_TIME_BYTES;

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum MeshSeqChannelDraft {
    Datagram {
        summary: MeshSeqSummaryRecord,
        byte_count: u32,
        max_bytes: u32,
    },
    GroupText {
        summary: MeshSeqSummaryRecord,
        byte_count: u32,
        max_bytes: u32,
    },
    Oversized {
        byte_count: u32,
        max_bytes: u32,
    },
    RequiresChannelDataFirmware {
        summary: Option<MeshSeqSummaryRecord>,
    },
}

impl MeshSeqChannelDraft {
    pub fn preview_summary(&self) -> Option<&MeshSeqSummaryRecord> {
        match self {
            Self::Datagram { summary, .. } | Self::GroupText { summary, .. } => Some(summary),
            Self::RequiresChannelDataFirmware { summary } => summary.as_ref(),
            Self::Oversized { .. } => None,
        }
    }

    pub const fn is_sendable(&self) -> bool {
        match self {
            Self::Datagram {
                byte_count,
                max_bytes,
                ..
            }
            | Self::GroupText {
                byte_count,
                max_bytes,
                ..
            } => *byte_count <= *max_bytes,
            Self::Oversized { .. } | Self::RequiresChannelDataFirmware { .. } => false,
        }
    }

    pub const fn is_over_limit(&self) -> bool {
        match self {
            Self::Datagram {
                byte_count,
                max_bytes,
                ..
            }
            | Self::GroupText {
                byte_count,
                max_bytes,
                ..
            } => *byte_count > *max_bytes,
            Self::Oversized { .. } => true,
            Self::RequiresChannelDataFirmware { .. } => false,
        }
    }
}

pub fn evaluate_channel_draft(
    text: &str,
    sender_name_byte_count: u32,
    supports_channel_data: Option<bool>,
    sender_name: Option<&str>,
) -> Option<MeshSeqChannelDraft> {
    let parsed = parse_pasted_summary(text, Some(MAXIMUM_INSPECTABLE_BODY_CHARS))?;
    let safe_name_bytes = sender_name_byte_count as usize;
    let datagram_name_bytes = match sender_name {
        Some(name) => clean_mesh_seq_name(name).len(),
        None => safe_name_bytes,
    };

    let (canonical_text, raw_payload, summary) = match parsed {
        MeshSeqPastedSummary::Oversized { cleaned_body_bytes } => {
            return Some(evaluate_oversized(
                cleaned_body_bytes as usize,
                datagram_name_bytes,
                supports_channel_data,
            ));
        }
        MeshSeqPastedSummary::Valid {
            canonical_text,
            raw_payload,
            summary,
        } => (canonical_text, raw_payload, summary),
    };

    if supports_channel_data == Some(false) {
        let max_text_bytes = max_composed_channel_text_bytes(safe_name_bytes);
        let canonical_bytes = canonical_text.len();
        if canonical_bytes <= max_text_bytes {
            return Some(MeshSeqChannelDraft::GroupText {
                summary,
                byte_count: u32::try_from(canonical_bytes).unwrap_or(u32::MAX),
                max_bytes: u32::try_from(max_text_bytes).unwrap_or(u32::MAX),
            });
        }
        return Some(MeshSeqChannelDraft::RequiresChannelDataFirmware {
            summary: Some(summary),
        });
    }

    let wire_bytes = channel_app_data_envelope_framed_len(
        FORMAT_HEADER_BYTES.saturating_add(raw_payload.len()),
        datagram_name_bytes,
    );
    Some(MeshSeqChannelDraft::Datagram {
        summary,
        byte_count: u32::try_from(wire_bytes).unwrap_or(u32::MAX),
        max_bytes: u32::try_from(MAXIMUM_CHANNEL_DATA_BYTES).unwrap_or(u32::MAX),
    })
}

fn evaluate_oversized(
    body_char_count: usize,
    sender_name_byte_count: usize,
    supports_channel_data: Option<bool>,
) -> MeshSeqChannelDraft {
    let pairs = body_char_count / BASE91_PAIR_CHARS;
    let lower_bound_bytes = pairs
        .checked_mul(BASE91_MINIMUM_PAIR_BITS)
        .map(|bits| bits / BITS_PER_BYTE)
        .unwrap_or(usize::MAX);
    let payload_lower_bound = lower_bound_bytes.saturating_add(FORMAT_HEADER_BYTES);
    let wire_lower_bound =
        channel_app_data_envelope_framed_len(payload_lower_bound, sender_name_byte_count);
    if supports_channel_data == Some(false) && wire_lower_bound <= MAXIMUM_CHANNEL_DATA_BYTES {
        return MeshSeqChannelDraft::RequiresChannelDataFirmware { summary: None };
    }
    MeshSeqChannelDraft::Oversized {
        byte_count: u32::try_from(wire_lower_bound).unwrap_or(u32::MAX),
        max_bytes: u32::try_from(MAXIMUM_CHANNEL_DATA_BYTES).unwrap_or(u32::MAX),
    }
}
