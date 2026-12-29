use std::collections::BTreeMap;

use sha2::{Digest, Sha256};

use crate::grapheme::{graphemes, is_emoji_grapheme};
use crate::media::{MessageTransport, classify_channel_datagram_for_transport};

const CROCKFORD_ALPHABET: &[u8; 32] = b"0123456789abcdefghjkmnpqrstvwxyz";
const DART_HASH_BIT_MASK: u32 = (1 << 30) - 1;
const MCO_REACTION_WIRE_LEN: usize = 9;
const MCO_DART_HASH_UTF16_PREFIX_LEN: usize = 5;

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ParsedReaction {
    pub emoji: String,
    pub target_sender: String,
    pub message_hash: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ParsedDmReaction {
    pub emoji: String,
    pub message_hash: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ParsedMcoReaction {
    pub emoji: String,
    pub dart_hash: String,
}

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ReactionSummaryInput {
    pub emoji: String,
    pub received_at: f64,
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ReactionSummaryEntry {
    pub emoji: String,
    pub count: u32,
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ChannelReactionTarget {
    pub sender_name: String,
    pub message_hash: String,
}

// Indexed by the 2-hex-digit wire code in `r:<hash>:<idx>`; positions are wire-frozen.
pub const MCO_EMOJI_TABLE: &[&str] = &[
    "👍",
    "❤️",
    "😂",
    "🎉",
    "👏",
    "🔥",
    "😀",
    "😃",
    "😄",
    "😁",
    "😅",
    "😂",
    "🤣",
    "😊",
    "😇",
    "🙂",
    "🙃",
    "😉",
    "😌",
    "😍",
    "🥰",
    "😘",
    "😗",
    "😙",
    "😚",
    "😋",
    "😛",
    "😝",
    "😜",
    "🤪",
    "🤨",
    "🧐",
    "🤓",
    "😎",
    "🥸",
    "🤩",
    "🥳",
    "😏",
    "😒",
    "😞",
    "😔",
    "😟",
    "😕",
    "🙁",
    "😣",
    "😖",
    "😫",
    "😩",
    "🥺",
    "😢",
    "😭",
    "😤",
    "😠",
    "😡",
    "🤬",
    "🤯",
    "😳",
    "🥵",
    "🥶",
    "😱",
    "😨",
    "😰",
    "😥",
    "😓",
    "🤗",
    "🤔",
    "🤭",
    "🤫",
    "🤥",
    "😶",
    "👍",
    "👎",
    "👊",
    "✊",
    "🤛",
    "🤜",
    "🤞",
    "✌️",
    "🤟",
    "🤘",
    "👌",
    "🤌",
    "🤏",
    "👈",
    "👉",
    "👆",
    "👇",
    "☝️",
    "👋",
    "🤚",
    "🖐️",
    "✋",
    "🖖",
    "👏",
    "🙌",
    "👐",
    "🤲",
    "🤝",
    "🙏",
    "✍️",
    "💅",
    "🤳",
    "💪",
    "❤️",
    "🧡",
    "💛",
    "💚",
    "💙",
    "💜",
    "🖤",
    "🤍",
    "🤎",
    "💔",
    "❤️‍🔥",
    "❤️‍🩹",
    "💕",
    "💞",
    "💓",
    "💗",
    "💖",
    "💘",
    "💝",
    "💟",
    "💌",
    "💢",
    "💥",
    "💫",
    "💦",
    "💨",
    "🕳️",
    "💬",
    "👁️‍🗨️",
    "🗨️",
    "🗯️",
    "💭",
    "🎉",
    "🎊",
    "🎈",
    "🎁",
    "🎀",
    "🪅",
    "🪆",
    "🏆",
    "🥇",
    "🥈",
    "🥉",
    "⚽",
    "⚾",
    "🥎",
    "🏀",
    "🏐",
    "🏈",
    "🏉",
    "🎾",
    "🥏",
    "🎳",
    "🏏",
    "🏑",
    "🏒",
    "🥍",
    "🏓",
    "🏸",
    "🥊",
    "🥋",
    "🥅",
    "⛳",
    "🔥",
    "⭐",
    "🌟",
    "✨",
    "⚡",
    "💡",
    "🔦",
    "🏮",
    "🪔",
    "📱",
    "💻",
    "⌚",
    "📷",
    "📺",
    "📻",
    "🎵",
    "🎶",
    "🚀",
];

const fn decode_crockford_byte(byte: u8) -> Option<u8> {
    match byte {
        b'0' | b'O' | b'o' => Some(0),
        b'1' | b'I' | b'i' | b'L' | b'l' => Some(1),
        b'2'..=b'9' => Some(byte - b'0'),
        b'a'..=b'h' => Some(10 + (byte - b'a')),
        b'A'..=b'H' => Some(10 + (byte - b'A')),
        b'j' | b'J' => Some(18),
        b'k' | b'K' => Some(19),
        b'm' | b'M' => Some(20),
        b'n' | b'N' => Some(21),
        b'p'..=b't' => Some(22 + (byte - b'p')),
        b'P'..=b'T' => Some(22 + (byte - b'P')),
        b'v'..=b'z' => Some(27 + (byte - b'v')),
        b'V'..=b'Z' => Some(27 + (byte - b'V')),
        _ => None,
    }
}

fn encode_crockford_5(bytes: [u8; 5]) -> String {
    let bits = u64::from_be_bytes([0, 0, 0, bytes[0], bytes[1], bytes[2], bytes[3], bytes[4]]);
    let mut out = String::with_capacity(8);
    for step in 0..8 {
        let shift = 35 - step * 5;
        let idx = ((bits >> shift) & 0x1F) as usize;
        out.push(char::from(CROCKFORD_ALPHABET[idx]));
    }
    out
}

fn normalize_crockford_8(raw: &str) -> Option<String> {
    if raw.len() != 8 {
        return None;
    }
    let mut out = String::with_capacity(8);
    for byte in raw.bytes() {
        let idx = decode_crockford_byte(byte)? as usize;
        out.push(char::from(CROCKFORD_ALPHABET[idx]));
    }
    Some(out)
}

fn crockford_hash(data: &[u8]) -> String {
    let digest = Sha256::digest(data);
    let mut prefix = [0u8; 5];
    prefix.copy_from_slice(&digest[..5]);
    encode_crockford_5(prefix)
}

fn is_single_reaction_emoji(value: &str) -> bool {
    let mut iter = graphemes(value);
    let Some(first) = iter.next() else {
        return false;
    };
    iter.next().is_none() && is_emoji_grapheme(first)
}

pub fn generate_message_hash(text: &str, timestamp: u32) -> String {
    let mut buf = Vec::with_capacity(text.len() + 4);
    buf.extend_from_slice(text.as_bytes());
    buf.extend_from_slice(&timestamp.to_le_bytes());
    crockford_hash(&buf)
}

pub fn generate_untimed_hash(data: &[u8]) -> String {
    let mut framed = Vec::with_capacity(1 + data.len());
    framed.push(0x01);
    framed.extend_from_slice(data);
    crockford_hash(&framed)
}

pub fn parse_channel_reaction(text: &str) -> Option<ParsedReaction> {
    let (without_hash, raw_hash) = text.rsplit_once('\n')?;
    let message_hash = normalize_crockford_8(raw_hash)?;
    let (before_mention, after_at_bracket) = without_hash.split_once("@[")?;

    let (emoji, sender) = if before_mention.is_empty() {
        let (sender, emoji) = after_at_bracket.split_once(']')?;
        (emoji, sender)
    } else {
        let sender = after_at_bracket.strip_suffix(']')?;
        (before_mention, sender)
    };

    if sender.is_empty() || !is_single_reaction_emoji(emoji) {
        return None;
    }
    Some(ParsedReaction {
        emoji: emoji.to_owned(),
        target_sender: sender.to_owned(),
        message_hash,
    })
}

pub fn parse_dm_reaction(text: &str) -> Option<ParsedDmReaction> {
    if text.contains("@[") {
        return None;
    }
    let (emoji, raw_hash) = text.rsplit_once('\n')?;
    let message_hash = normalize_crockford_8(raw_hash)?;
    if !is_single_reaction_emoji(emoji) {
        return None;
    }
    Some(ParsedDmReaction {
        emoji: emoji.to_owned(),
        message_hash,
    })
}

pub fn parse_mco_reaction(text: &str) -> Option<ParsedMcoReaction> {
    if text.len() != MCO_REACTION_WIRE_LEN {
        return None;
    }
    let bytes = text.as_bytes();
    if bytes.get(..2) != Some(b"r:") || bytes.get(6) != Some(&b':') {
        return None;
    }
    let hash_str = text.get(2..6)?;
    let idx_str = text.get(7..9)?;
    let is_lower_hex = |s: &str| {
        s.bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
    };
    if !is_lower_hex(hash_str) || !is_lower_hex(idx_str) {
        return None;
    }
    let idx = u8::from_str_radix(idx_str, 16).ok()? as usize;
    let &emoji = MCO_EMOJI_TABLE.get(idx)?;
    Some(ParsedMcoReaction {
        emoji: emoji.to_owned(),
        dart_hash: hash_str.to_owned(),
    })
}

pub fn is_parsed_non_mco_reaction(text: &str, is_dm: bool) -> bool {
    if is_dm {
        parse_dm_reaction(text).is_some()
    } else {
        parse_channel_reaction(text).is_some()
    }
}

pub fn is_reaction_text(text: &str, is_dm: bool) -> bool {
    parse_mco_reaction(text).is_some() || is_parsed_non_mco_reaction(text, is_dm)
}

pub fn dart_string_hash(code_units: &[u16]) -> u32 {
    let mut hash: u32 = 0;
    for &unit in code_units {
        hash = hash.wrapping_add(u32::from(unit));
        hash = hash.wrapping_add(hash.wrapping_shl(10));
        hash ^= hash >> 6;
    }
    hash = hash.wrapping_add(hash.wrapping_shl(3));
    hash ^= hash >> 11;
    hash = hash.wrapping_add(hash.wrapping_shl(15));
    hash &= DART_HASH_BIT_MASK;
    if hash == 0 { 1 } else { hash }
}

pub fn compute_mco_reaction_hash(timestamp: u32, sender_name: Option<&str>, text: &str) -> String {
    let mut code_units = Vec::new();
    let ts_str = timestamp.to_string();
    code_units.extend(ts_str.encode_utf16());
    if let Some(sender) = sender_name {
        code_units.extend(sender.encode_utf16());
    }
    code_units.extend(text.encode_utf16().take(MCO_DART_HASH_UTF16_PREFIX_LEN));
    let hash = dart_string_hash(&code_units) & 0xFFFF;
    format!("{hash:04x}")
}

pub fn build_reaction_summary_entries<'a>(
    reactions: impl IntoIterator<Item = (&'a str, f64)>,
) -> Vec<ReactionSummaryEntry> {
    let mut grouped: BTreeMap<&'a str, (u32, f64)> = BTreeMap::new();
    for (emoji, received_at) in reactions {
        grouped
            .entry(emoji)
            .and_modify(|(count, earliest)| {
                *count = count.saturating_add(1);
                *earliest = earliest.min(received_at);
            })
            .or_insert((1, received_at));
    }
    let mut entries: Vec<(&'a str, u32, f64)> = grouped
        .into_iter()
        .map(|(emoji, (count, earliest))| (emoji, count, earliest))
        .collect();
    entries.sort_by(|a, b| {
        b.1.cmp(&a.1)
            .then_with(|| a.2.total_cmp(&b.2))
            .then_with(|| a.0.cmp(b.0))
    });
    entries
        .into_iter()
        .map(|(emoji, count, _)| ReactionSummaryEntry {
            emoji: emoji.to_owned(),
            count,
        })
        .collect()
}

pub fn format_reaction_summary_entries(entries: &[ReactionSummaryEntry]) -> Option<String> {
    if entries.is_empty() {
        return None;
    }
    Some(
        entries
            .iter()
            .map(|entry| format!("{}:{}", entry.emoji, entry.count))
            .collect::<Vec<_>>()
            .join(","),
    )
}

pub fn parse_reaction_summary(summary: &str) -> Vec<ReactionSummaryEntry> {
    if summary.is_empty() {
        return Vec::new();
    }
    summary
        .split(',')
        .filter_map(|item| {
            let (emoji, raw_count) = item.rsplit_once(':')?;
            if emoji.is_empty() {
                return None;
            }
            let count = raw_count.parse::<u32>().ok().filter(|&c| c > 0)?;
            Some(ReactionSummaryEntry {
                emoji: emoji.to_owned(),
                count,
            })
        })
        .collect()
}

pub fn format_reaction_summary<'a>(
    reactions: impl IntoIterator<Item = (&'a str, f64)>,
) -> Option<String> {
    format_reaction_summary_entries(&build_reaction_summary_entries(reactions))
}

#[allow(clippy::too_many_arguments)]
pub fn channel_reaction_target_for_transport(
    transport: MessageTransport,
    channel_index: Option<u8>,
    is_outgoing: bool,
    text: &str,
    timestamp: u32,
    sender_timestamp: Option<u32>,
    sender_node_name: Option<&str>,
    local_node_name: Option<&str>,
) -> Option<ChannelReactionTarget> {
    channel_index?;
    let sender = if is_outgoing {
        sender_node_name.or(local_node_name)
    } else {
        sender_node_name
    }?;
    if sender.is_empty() {
        return None;
    }
    if let Some((_, data_field)) = classify_channel_datagram_for_transport(
        transport,
        text,
        timestamp,
        sender_timestamp,
        sender_node_name,
    ) {
        return Some(ChannelReactionTarget {
            sender_name: sender.to_owned(),
            message_hash: generate_untimed_hash(&data_field),
        });
    }
    let reaction_ts = sender_timestamp.unwrap_or(timestamp);
    Some(ChannelReactionTarget {
        sender_name: sender.to_owned(),
        message_hash: generate_message_hash(text, reaction_ts),
    })
}
