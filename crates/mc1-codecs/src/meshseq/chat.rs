use std::borrow::Cow;
use std::mem;

use crate::media::{
    decode_base91, encode_base91, encode_channel_app_data_envelope, is_base91_text,
};

use super::decoder::{
    DEFAULT_SYNCHRONOUS_EVENT_CAP, MeshSeqSummaryRecord, decode_song_capped, make_summary,
};
use super::error::MeshSeqCodecError;
use super::song::MeshSeqSong;
use super::text::{
    clean_mesh_seq_text, is_dropped_text_scalar, is_invisible_dropped_scalar,
    is_token_whitespace_scalar, trim_mesh_seq_text_edges,
};

pub const TEXT_PREFIX: &str = "sq1:";
pub const FORMAT_BYTE: u8 = 0x44;
pub const MAXIMUM_INSPECTABLE_BODY_CHARS: usize = 240;

const TRAILING_PUNCT: &[char] = &['.', ',', ')', '!', '?', ':', '"'];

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

#[derive(Debug, Clone, PartialEq)]
pub enum MeshSeqPastedSummary {
    Valid {
        canonical_text: String,
        raw_payload: Vec<u8>,
        summary: MeshSeqSummaryRecord,
    },
    Oversized {
        cleaned_body_bytes: u32,
    },
}

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct MeshSeqChatMatchRecord {
    pub start_utf16: u32,
    pub end_utf16: u32,
    pub canonical_text: String,
    pub raw_payload: Vec<u8>,
    pub summary: MeshSeqSummaryRecord,
}

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct MeshSeqChatParseRecord {
    pub matches: Vec<MeshSeqChatMatchRecord>,
    pub prose_text: String,
}

pub fn validate_payload(payload: &[u8]) -> Result<(), MeshSeqCodecError> {
    decode_song_capped(payload, DEFAULT_SYNCHRONOUS_EVENT_CAP).map(|_| ())
}

pub(crate) fn parse_pasted_mesh_seq(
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
        canonical_text: format!("{TEXT_PREFIX}{cleaned}"),
        raw_payload: raw,
    })
}

pub fn inspect_pasted_mesh_seq(
    text: &str,
    max_body_bytes: Option<usize>,
) -> Option<MeshSeqPastedBody> {
    match parse_pasted_mesh_seq(text, max_body_bytes)? {
        MeshSeqPastedBody::Oversized { cleaned_body_bytes } => {
            Some(MeshSeqPastedBody::Oversized { cleaned_body_bytes })
        }
        MeshSeqPastedBody::Valid {
            canonical_text,
            raw_payload,
        } => {
            validate_payload(&raw_payload).ok()?;
            Some(MeshSeqPastedBody::Valid {
                canonical_text,
                raw_payload,
            })
        }
    }
}

pub fn parse_pasted_summary(
    text: &str,
    max_body_bytes: Option<usize>,
) -> Option<MeshSeqPastedSummary> {
    match parse_pasted_mesh_seq(text, max_body_bytes)? {
        MeshSeqPastedBody::Oversized { cleaned_body_bytes } => {
            Some(MeshSeqPastedSummary::Oversized { cleaned_body_bytes })
        }
        MeshSeqPastedBody::Valid {
            canonical_text,
            raw_payload,
        } => {
            let song = decode_song_capped(&raw_payload, DEFAULT_SYNCHRONOUS_EVENT_CAP).ok()?;
            let summary = make_summary(&song, raw_payload.len(), &canonical_text);
            Some(MeshSeqPastedSummary::Valid {
                canonical_text,
                raw_payload,
                summary,
            })
        }
    }
}

pub fn parse_channel_mesh_seq(text: &str) -> Option<(String, Vec<u8>)> {
    let (cleaned, raw, _) = parse_sq1_body(strip_sq1_body(text)?)?;
    Some((format!("{TEXT_PREFIX}{cleaned}"), raw))
}

pub fn mesh_seq_data_field(text: &str, sender_name: &str, send_time: u32) -> Option<Vec<u8>> {
    let (_, raw) = parse_channel_mesh_seq(text)?;
    let mut payload = Vec::with_capacity(5 + raw.len());
    payload.push(FORMAT_BYTE);
    payload.extend_from_slice(&send_time.to_le_bytes());
    payload.extend_from_slice(&raw);
    Some(encode_channel_app_data_envelope(&payload, sender_name))
}

pub fn prose_excluding_sequences(raw: &str) -> Option<Cow<'_, str>> {
    if !raw.contains(TEXT_PREFIX) {
        return Some(Cow::Borrowed(raw));
    }
    let mut matches = Vec::new();
    for_each_sq1_span(raw, |start, end, _, _, _| matches.push((start, end)));
    if matches.is_empty() {
        return Some(Cow::Borrowed(raw));
    }
    let prose = build_prose_text(raw, &matches);
    (!prose.is_empty()).then_some(Cow::Owned(prose))
}

pub fn parse_payload_summary(payload: &[u8]) -> Option<MeshSeqSummaryRecord> {
    if payload.is_empty() {
        return None;
    }
    let song = decode_song_capped(payload, DEFAULT_SYNCHRONOUS_EVENT_CAP).ok()?;
    let canonical_text = format!("{TEXT_PREFIX}{}", encode_base91(payload));
    Some(make_summary(&song, payload.len(), &canonical_text))
}

pub fn fast_display_summary_payload(payload: &[u8], fallback_title: &str) -> Option<String> {
    if payload.is_empty() {
        return None;
    }
    let song = decode_song_capped(payload, DEFAULT_SYNCHRONOUS_EVENT_CAP).ok()?;
    let title = song
        .message
        .as_deref()
        .map(str::trim)
        .filter(|t| !t.is_empty());
    match title {
        Some(title) => Some(format!("♪ {title}")),
        None => Some(fallback_title.to_owned()),
    }
}

pub fn parse_chat_summaries(text: &str) -> Option<MeshSeqChatParseRecord> {
    if !text.contains(TEXT_PREFIX) {
        return None;
    }
    let decoded_spans = scan_decoded_spans(text);
    if decoded_spans.is_empty() {
        return None;
    }
    let byte_spans: Vec<(usize, usize)> = decoded_spans.iter().map(|s| (s.start, s.end)).collect();
    let prose_text = build_prose_text(text, &byte_spans);
    let mut matches = Vec::with_capacity(decoded_spans.len());
    let mut prev_byte = 0usize;
    let mut utf16_pos = 0usize;
    for span in decoded_spans {
        utf16_pos += text[prev_byte..span.start]
            .chars()
            .map(char::len_utf16)
            .sum::<usize>();
        let start_utf16 = utf16_pos;
        utf16_pos += text[span.start..span.end]
            .chars()
            .map(char::len_utf16)
            .sum::<usize>();
        let end_utf16 = utf16_pos;
        prev_byte = span.end;
        let canonical_text = format!("{TEXT_PREFIX}{}", span.cleaned);
        let summary = make_summary(&span.song, span.raw_payload.len(), &canonical_text);
        matches.push(MeshSeqChatMatchRecord {
            start_utf16: u32::try_from(start_utf16).unwrap_or(u32::MAX),
            end_utf16: u32::try_from(end_utf16).unwrap_or(u32::MAX),
            canonical_text,
            raw_payload: span.raw_payload,
            summary,
        });
    }
    Some(MeshSeqChatParseRecord {
        matches,
        prose_text,
    })
}

pub fn fast_display_summary_text(text: &str, fallback_title: &str) -> Option<String> {
    if !text.contains(TEXT_PREFIX) {
        return None;
    }
    let decoded_spans = scan_decoded_spans(text);
    if decoded_spans.is_empty() {
        return None;
    }
    let byte_spans: Vec<(usize, usize)> = decoded_spans.iter().map(|s| (s.start, s.end)).collect();
    let prose_text = build_prose_text(text, &byte_spans);
    let items: Vec<(usize, usize, Option<String>)> = decoded_spans
        .into_iter()
        .map(|span| {
            let title = span
                .song
                .message
                .as_deref()
                .map(str::trim)
                .filter(|t| !t.is_empty())
                .map(str::to_owned);
            (span.start, span.end, title)
        })
        .collect();
    if prose_text.is_empty() && items.len() == 1 {
        return match &items[0].2 {
            Some(title) => Some(format!("♪ {title}")),
            None => Some(fallback_title.to_owned()),
        };
    }
    let mut output = String::with_capacity(text.len());
    let mut cursor = 0usize;
    for (start, end, title) in items {
        output.push_str(&text[cursor..start]);
        match title {
            Some(title) => {
                output.push_str("♪ ");
                output.push_str(&title);
            }
            None if !fallback_title.is_empty() => {
                if fallback_title == "♪" {
                    output.push('♪');
                } else {
                    output.push_str("♪ ");
                    output.push_str(fallback_title);
                }
            }
            None => output.push('♪'),
        }
        cursor = end;
    }
    output.push_str(&text[cursor..]);
    Some(trim_mesh_seq_text_edges(&output))
}

struct DecodedSpan {
    start: usize,
    end: usize,
    cleaned: String,
    raw_payload: Vec<u8>,
    song: MeshSeqSong,
}

fn scan_decoded_spans(text: &str) -> Vec<DecodedSpan> {
    let mut matches = Vec::new();
    for_each_sq1_span(text, |start, end, cleaned, raw_payload, song| {
        matches.push(DecodedSpan {
            start,
            end,
            cleaned,
            raw_payload,
            song,
        });
    });
    matches
}

fn for_each_sq1_span(
    text: &str,
    mut on_match: impl FnMut(usize, usize, String, Vec<u8>, MeshSeqSong),
) {
    let mut cur = 0usize;
    while cur < text.len() {
        cur += prefix_len(&text[cur..], is_token_whitespace_scalar);
        if cur >= text.len() {
            break;
        }
        let tok_start = cur;
        cur += prefix_len(&text[cur..], |cp| !is_token_whitespace_scalar(cp));
        let start = tok_start + prefix_len(&text[tok_start..cur], is_invisible_dropped_scalar);
        if !text[start..cur].starts_with(TEXT_PREFIX) {
            continue;
        }
        let body = start + TEXT_PREFIX.len();
        if body >= cur {
            continue;
        }
        if let Some((cleaned, raw_payload, song)) = parse_sq1_body(&text[body..cur]) {
            on_match(start, cur, cleaned, raw_payload, song);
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
            && let Some((cleaned, raw_payload, song)) =
                parse_sq1_body(&text[body..vis_end - last.len_utf8()])
        {
            on_match(start, vis_end - last.len_utf8(), cleaned, raw_payload, song);
        }
    }
}

fn strip_sq1_body(text: &str) -> Option<&str> {
    let body = text
        .trim_matches(|c: char| is_dropped_text_scalar(c as u32))
        .strip_prefix(TEXT_PREFIX)?;
    if is_token_whitespace_scalar(body.chars().next()? as u32) {
        return None;
    }
    Some(body)
}

fn parse_sq1_body(body: &str) -> Option<(String, Vec<u8>, MeshSeqSong)> {
    let cleaned = clean_mesh_seq_text(body);
    if cleaned.is_empty()
        || cleaned.len() > MAXIMUM_INSPECTABLE_BODY_CHARS
        || !is_base91_text(&cleaned)
    {
        return None;
    }
    let raw = decode_base91(&cleaned).ok()?;
    if raw.is_empty() || encode_base91(&raw) != cleaned {
        return None;
    }
    let song = decode_song_capped(&raw, DEFAULT_SYNCHRONOUS_EVENT_CAP).ok()?;
    Some((cleaned, raw, song))
}

fn prefix_len(s: &str, pred: impl Fn(u32) -> bool) -> usize {
    s.chars()
        .take_while(|c| pred(*c as u32))
        .map(char::len_utf8)
        .sum()
}

fn build_prose_text(text: &str, matches: &[(usize, usize)]) -> String {
    let mut raw = String::with_capacity(text.len());
    let mut cur = 0usize;
    for &(s, e) in matches {
        raw.push_str(&text[cur..s]);
        cur = e;
    }
    raw.push_str(&text[cur..]);
    let trimmed = raw.trim_matches(|c: char| is_dropped_text_scalar(c as u32));
    let mut norm = String::with_capacity(trimmed.len());
    let mut ws = false;
    let mut prev_visible = false;
    let mut chars = trimmed.chars().peekable();
    while let Some(ch) = chars.next() {
        let cp = ch as u32;
        if cp == 0x200D {
            if prev_visible
                && chars
                    .peek()
                    .is_some_and(|&next| !is_dropped_text_scalar(next as u32))
            {
                norm.push(ch);
                ws = false;
            }
            prev_visible = false;
            continue;
        }
        if is_invisible_dropped_scalar(cp) {
            prev_visible = false;
            continue;
        }
        if is_token_whitespace_scalar(cp) && cp != 0x000A && cp != 0x000D {
            if !mem::replace(&mut ws, true) {
                norm.push(ch);
            }
            prev_visible = false;
        } else {
            norm.push(ch);
            ws = false;
            prev_visible = !is_token_whitespace_scalar(cp);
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
