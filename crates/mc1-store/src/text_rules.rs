use std::borrow::Cow;
use std::collections::{BTreeMap, BTreeSet};

use crate::channel_slots::ChannelKind;
use crate::codec::uuid_v4::UuidBytes;
use mc1_codecs::grapheme::graphemes;
use mc1_codecs::media::{is_mco_image_text, prose_excluding_sequences};

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum TextRulesKind {
    PublicChannel,
    HashtagChannel,
    PrivateChannel,
    DirectMessage,
    Room,
}

impl TextRulesKind {
    pub const ALL: [Self; 5] = [
        Self::PublicChannel,
        Self::HashtagChannel,
        Self::PrivateChannel,
        Self::DirectMessage,
        Self::Room,
    ];

    pub const fn as_sql_str(self) -> &'static str {
        match self {
            Self::PublicChannel => "public_channel",
            Self::HashtagChannel => "hashtag_channel",
            Self::PrivateChannel => "private_channel",
            Self::DirectMessage => "direct_message",
            Self::Room => "room",
        }
    }

    pub fn from_wire_str(raw: &str) -> Option<Self> {
        match raw {
            "public_channel" | "publicChannel" => Some(Self::PublicChannel),
            "hashtag_channel" | "hashtagChannel" => Some(Self::HashtagChannel),
            "private_channel" | "privateChannel" => Some(Self::PrivateChannel),
            "direct_message" | "directMessage" => Some(Self::DirectMessage),
            "room" => Some(Self::Room),
            _ => None,
        }
    }

    pub const fn from_channel_kind(kind: ChannelKind) -> Self {
        match kind {
            ChannelKind::Public => Self::PublicChannel,
            ChannelKind::Hashtag => Self::HashtagChannel,
            ChannelKind::Private => Self::PrivateChannel,
        }
    }

    pub fn for_channel_secret(name: &str, secret: &[u8]) -> Self {
        Self::from_channel_kind(ChannelKind::classify(name, secret))
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct TextRulesKey {
    pub radio_id: UuidBytes,
    pub conversation_id: UuidBytes,
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum TextRulesSelection {
    Off,
    All,
    Fixed(BTreeSet<TextRulesKey>),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum TextRuleLookIn {
    #[serde(alias = "message")]
    Message,
    #[serde(alias = "sender")]
    Sender,
    #[serde(alias = "messageOrSender")]
    MessageOrSender,
}

impl TextRuleLookIn {
    pub const fn as_sql_str(self) -> &'static str {
        match self {
            Self::Message => "message",
            Self::Sender => "sender",
            Self::MessageOrSender => "message_or_sender",
        }
    }

    pub fn from_sql_str(raw: &str) -> Option<Self> {
        match raw {
            "message" => Some(Self::Message),
            "sender" => Some(Self::Sender),
            "message_or_sender" => Some(Self::MessageOrSender),
            _ => None,
        }
    }

    pub fn from_wire_str(raw: &str) -> Option<Self> {
        match raw {
            "message" => Some(Self::Message),
            "sender" => Some(Self::Sender),
            "message_or_sender" | "messageOrSender" => Some(Self::MessageOrSender),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum TextRuleMatchKind {
    #[serde(alias = "contains")]
    Contains,
    #[serde(alias = "wholeField")]
    WholeField,
}

impl TextRuleMatchKind {
    pub const fn as_sql_str(self) -> &'static str {
        match self {
            Self::Contains => "contains",
            Self::WholeField => "whole_field",
        }
    }

    pub fn from_sql_str(raw: &str) -> Option<Self> {
        match raw {
            "contains" => Some(Self::Contains),
            "whole_field" => Some(Self::WholeField),
            _ => None,
        }
    }

    pub fn from_wire_str(raw: &str) -> Option<Self> {
        match raw {
            "contains" => Some(Self::Contains),
            "whole_field" | "wholeField" => Some(Self::WholeField),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct TextRule {
    #[serde(with = "crate::backup::serde_codecs::uuid_str")]
    pub id: UuidBytes,
    pub phrase: String,
    #[serde(alias = "lookIn")]
    pub look_in: TextRuleLookIn,
    #[serde(alias = "match")]
    pub match_kind: TextRuleMatchKind,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct TextRuleHighlight {
    pub location: u32,
    pub length: u32,
}

#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct TextRuleMatch {
    pub rule: TextRule,
    #[serde(alias = "bodyHighlights")]
    pub body_highlights: Vec<TextRuleHighlight>,
    #[serde(alias = "senderHighlights")]
    pub sender_highlights: Vec<TextRuleHighlight>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct TextRulesPreference {
    selections: BTreeMap<TextRulesKind, TextRulesSelection>,
    rules: Vec<TextRule>,
}

#[cfg(feature = "uniffi")]
mod uniffi_types {
    use super::*;
    use std::collections::HashMap;

    type TextRulesKeySet = BTreeSet<TextRulesKey>;
    type TextRulesSelectionsMap = BTreeMap<TextRulesKind, TextRulesSelection>;

    uniffi::custom_type!(TextRulesKeySet, Vec<TextRulesKey>, {
        remote,
        lower: |s| s.into_iter().collect(),
        try_lift: |v| Ok(v.into_iter().collect()),
    });

    uniffi::custom_type!(TextRulesSelectionsMap, HashMap<TextRulesKind, TextRulesSelection>, {
        remote,
        lower: |m| m.into_iter().collect(),
        try_lift: |m| Ok(m.into_iter().collect()),
    });
}

impl Default for TextRulesPreference {
    fn default() -> Self {
        Self {
            selections: default_selections(),
            rules: Vec::new(),
        }
    }
}

fn default_selections() -> BTreeMap<TextRulesKind, TextRulesSelection> {
    let mut map = BTreeMap::new();
    map.insert(TextRulesKind::PublicChannel, TextRulesSelection::All);
    map.insert(TextRulesKind::HashtagChannel, TextRulesSelection::All);
    map.insert(TextRulesKind::PrivateChannel, TextRulesSelection::Off);
    map.insert(TextRulesKind::DirectMessage, TextRulesSelection::Off);
    map.insert(TextRulesKind::Room, TextRulesSelection::Off);
    map
}

impl TextRulesPreference {
    pub fn new(
        selections: BTreeMap<TextRulesKind, TextRulesSelection>,
        rules: Vec<TextRule>,
    ) -> Self {
        let mut merged = default_selections();
        for (kind, sel) in selections {
            merged.insert(kind, sel);
        }
        let mut seen_ids = BTreeSet::new();
        let mut valid_rules = Vec::with_capacity(rules.len());
        for rule in rules {
            if rule.phrase.trim().is_empty() || !seen_ids.insert(rule.id) {
                continue;
            }
            valid_rules.push(rule);
        }
        Self {
            selections: merged,
            rules: valid_rules,
        }
    }

    pub fn normalized(self) -> Self {
        Self::new(self.selections, self.rules)
    }

    pub fn rules(&self) -> &[TextRule] {
        &self.rules
    }

    pub fn selection(&self, kind: TextRulesKind) -> &TextRulesSelection {
        self.selections
            .get(&kind)
            .unwrap_or(&TextRulesSelection::Off)
    }

    pub fn effective(&self, kind: TextRulesKind, key: Option<TextRulesKey>) -> bool {
        match self.selection(kind) {
            TextRulesSelection::Off => false,
            TextRulesSelection::All => true,
            TextRulesSelection::Fixed(keys) => key.is_some_and(|k| keys.contains(&k)),
        }
    }

    pub fn first_match(&self, body: Option<&str>, sender: Option<&str>) -> Option<TextRuleMatch> {
        let effective_body: Option<Cow<'_, str>> = body.and_then(|raw| {
            if is_mco_image_text(raw) {
                None
            } else {
                prose_excluding_sequences(raw)
            }
        });
        let body_str = effective_body.as_deref();
        for rule in &self.rules {
            let body_highlights = if rule.look_in == TextRuleLookIn::Sender {
                Vec::new()
            } else {
                highlights(body_str, rule)
            };
            let sender_highlights = if rule.look_in == TextRuleLookIn::Message {
                Vec::new()
            } else {
                highlights(sender, rule)
            };
            if !body_highlights.is_empty() || !sender_highlights.is_empty() {
                return Some(TextRuleMatch {
                    rule: rule.clone(),
                    body_highlights,
                    sender_highlights,
                });
            }
        }
        None
    }
}

fn highlights(field: Option<&str>, rule: &TextRule) -> Vec<TextRuleHighlight> {
    let Some(field) = field else {
        return Vec::new();
    };
    if field.is_empty() || rule.phrase.is_empty() {
        return Vec::new();
    }
    let hay = fold_literal_with_offsets(field);
    let needle: Vec<char> = rule.phrase.chars().flat_map(char::to_lowercase).collect();
    if needle.is_empty() || hay.len() < needle.len() {
        return Vec::new();
    }

    if rule.match_kind == TextRuleMatchKind::WholeField {
        let matches = hay.len() == needle.len()
            && hay
                .iter()
                .zip(needle.iter())
                .all(|((hc, _, _), nc)| hc == nc);
        return if matches {
            u32::try_from(field.len())
                .ok()
                .map(|length| {
                    vec![TextRuleHighlight {
                        location: 0,
                        length,
                    }]
                })
                .unwrap_or_default()
        } else {
            Vec::new()
        };
    }

    let grapheme_spans = collect_grapheme_spans(field);
    let mut span_cursor = 0usize;
    let mut out = Vec::new();
    let mut hay_idx = 0usize;
    let limit = hay.len().saturating_sub(needle.len());
    while hay_idx <= limit {
        let matched = hay[hay_idx..]
            .iter()
            .zip(needle.iter())
            .all(|((hc, _, _), nc)| hc == nc);
        if matched {
            let match_start = hay[hay_idx].1;
            let end_idx = hay_idx + needle.len() - 1;
            let match_end = hay[end_idx].2;
            if let Some(h) =
                expand_to_grapheme_utf8(&grapheme_spans, &mut span_cursor, match_start, match_end)
                && out.last() != Some(&h)
            {
                out.push(h);
            }
            let mut next = end_idx + 1;
            while next < hay.len() && hay[next].1 < match_end {
                next += 1;
            }
            hay_idx = next;
        } else {
            hay_idx += 1;
        }
    }
    out
}

fn fold_literal_with_offsets(s: &str) -> Vec<(char, usize, usize)> {
    let mut out = Vec::with_capacity(s.len());
    for (start, ch) in s.char_indices() {
        let end = start + ch.len_utf8();
        for lower in ch.to_lowercase() {
            out.push((lower, start, end));
        }
    }
    out
}

fn collect_grapheme_spans(s: &str) -> Vec<(usize, usize)> {
    let mut spans = Vec::new();
    let mut byte_cursor = 0usize;
    for g in graphemes(s) {
        let byte_end = byte_cursor + g.len();
        spans.push((byte_cursor, byte_end));
        byte_cursor = byte_end;
    }
    spans
}

fn expand_to_grapheme_utf8(
    spans: &[(usize, usize)],
    cursor: &mut usize,
    match_start: usize,
    match_end: usize,
) -> Option<TextRuleHighlight> {
    while *cursor < spans.len() && spans[*cursor].1 <= match_start {
        *cursor += 1;
    }
    let start_idx = *cursor;
    let mut end_idx = start_idx;
    while end_idx < spans.len() && spans[end_idx].0 < match_end {
        end_idx += 1;
    }
    if start_idx < end_idx {
        let byte_start = spans[start_idx].0;
        let byte_len = spans[end_idx - 1].1 - byte_start;
        *cursor = end_idx.saturating_sub(1);
        Some(TextRuleHighlight {
            location: u32::try_from(byte_start).ok()?,
            length: u32::try_from(byte_len).ok()?,
        })
    } else {
        None
    }
}
