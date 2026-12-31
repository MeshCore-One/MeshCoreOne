//! Cross-platform Quick Replies token taxonomy, template codec, JSON persistence, and resolver.

use std::collections::HashSet;

use serde_json::{Map, Value};

use crate::identity::{format_uuid_upper, parse_uuid};
use crate::maidenhead::{MaidenheadPrecision, encode_maidenhead};

const SINGULAR_HOP_COUNT: usize = 1;
const SINGULAR_HOP_LABEL: &str = "hop";
const PLURAL_HOP_LABEL: &str = "hops";
const SNR_SCALE: f64 = 10.0;
const MIN_LATITUDE: f64 = -90.0;
const MAX_LATITUDE: f64 = 90.0;
const MIN_LONGITUDE: f64 = -180.0;
const MAX_LONGITUDE: f64 = 180.0;
const METERS_PER_FOOT: f64 = 0.3048;

pub const ACK_PATH_TEMPLATE_ID: &str = "A1E0B4C2-1001-4D8E-9A11-000000000001";
pub const ACK_SIGNAL_TEMPLATE_ID: &str = "A1E0B4C2-1002-4D8E-9A11-000000000002";
pub const HEARD_VIA_TEMPLATE_ID: &str = "A1E0B4C2-1003-4D8E-9A11-000000000003";
pub const QUICK_TEST_TEMPLATE_ID: &str = "A1E0B4C2-1004-4D8E-9A11-000000000004";

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Default)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum MeasurementSystem {
    #[default]
    Metric,
    Imperial,
}

/// Determines the measurement system for a BCP-47 or POSIX locale tag (or bare 2-letter region code).
///
/// Only `US`, `LR`, and `MM` regions map to `Imperial`; all other regions (including `GB` / `UK`)
/// map to `Metric`.
pub fn measurement_system_for_locale(locale_tag: &str) -> MeasurementSystem {
    let trimmed = locale_tag.trim();
    if trimmed.is_empty() {
        return MeasurementSystem::Metric;
    }
    let without_modifiers = trimmed.split(['@', '.']).next().unwrap_or(trimmed);
    let subtags: Vec<&str> = without_modifiers
        .split(['-', '_'])
        .filter(|s| !s.is_empty())
        .collect();
    if subtags.is_empty() {
        return MeasurementSystem::Metric;
    }

    let region = if subtags.len() == 1 {
        let single = subtags[0];
        if single.len() == 2 && single.bytes().all(|b| b.is_ascii_alphabetic()) {
            Some(single)
        } else {
            None
        }
    } else {
        subtags[1..]
            .iter()
            .take_while(|tag| tag.len() > 1)
            .copied()
            .find(|tag| tag.len() == 2 && tag.bytes().all(|b| b.is_ascii_alphabetic()))
    };

    match region.map(str::to_ascii_uppercase).as_deref() {
        Some("US" | "LR" | "MM") => MeasurementSystem::Imperial,
        _ => MeasurementSystem::Metric,
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum QuickReplyCodecTemplateKind {
    MessageReply,
    QuickMessage,
}

impl QuickReplyCodecTemplateKind {
    pub const fn raw_value(self) -> &'static str {
        match self {
            Self::MessageReply => "messageReply",
            Self::QuickMessage => "quickMessage",
        }
    }

    pub fn from_raw(raw: &str) -> Option<Self> {
        match raw {
            "messageReply" => Some(Self::MessageReply),
            "quickMessage" => Some(Self::QuickMessage),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Default)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum QuickReplyCodecPathSeparator {
    #[default]
    Comma,
    Arrow,
    Space,
}

impl QuickReplyCodecPathSeparator {
    pub const fn raw_value(self) -> &'static str {
        match self {
            Self::Comma => "comma",
            Self::Arrow => "arrow",
            Self::Space => "space",
        }
    }

    pub fn from_raw(raw: &str) -> Option<Self> {
        match raw {
            "comma" => Some(Self::Comma),
            "arrow" => Some(Self::Arrow),
            "space" => Some(Self::Space),
            _ => None,
        }
    }

    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Comma => ",",
            Self::Arrow => " → ",
            Self::Space => " ",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Default)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum QuickReplyCodecZeroHopStyle {
    #[default]
    Direct,
    ZeroHop,
}

impl QuickReplyCodecZeroHopStyle {
    pub const fn raw_value(self) -> &'static str {
        match self {
            Self::Direct => "direct",
            Self::ZeroHop => "zeroHop",
        }
    }

    pub fn from_raw(raw: &str) -> Option<Self> {
        match raw {
            "direct" => Some(Self::Direct),
            "zeroHop" => Some(Self::ZeroHop),
            _ => None,
        }
    }

    pub const fn wire_text(self) -> &'static str {
        match self {
            Self::Direct => "direct",
            Self::ZeroHop => "0-hop",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct QuickReplyPathFormat {
    pub separator: QuickReplyCodecPathSeparator,
    pub uppercase_hex: bool,
    pub zero_hop_style: QuickReplyCodecZeroHopStyle,
}

impl Default for QuickReplyPathFormat {
    fn default() -> Self {
        Self {
            separator: QuickReplyCodecPathSeparator::Comma,
            uppercase_hex: true,
            zero_hop_style: QuickReplyCodecZeroHopStyle::Direct,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum QuickReplyCodecToken {
    Path,
    Sender,
    Hops,
    Snr,
    Rssi,
    LastHop,
    LastHopName,
    FirstHop,
    FirstHopName,
    MsgTime,
    Arrivals,
    Time,
    Utc,
    Date,
    Battery,
    Voltage,
    Region,
    Grid,
    Coords,
    Altitude,
}

impl QuickReplyCodecToken {
    pub const ALL: [Self; 20] = [
        Self::Path,
        Self::Sender,
        Self::Hops,
        Self::Snr,
        Self::Rssi,
        Self::LastHop,
        Self::LastHopName,
        Self::FirstHop,
        Self::FirstHopName,
        Self::MsgTime,
        Self::Arrivals,
        Self::Time,
        Self::Utc,
        Self::Date,
        Self::Battery,
        Self::Voltage,
        Self::Region,
        Self::Grid,
        Self::Coords,
        Self::Altitude,
    ];

    pub const QUICK_MESSAGE_TOKENS: [Self; 9] = [
        Self::Time,
        Self::Utc,
        Self::Date,
        Self::Battery,
        Self::Voltage,
        Self::Region,
        Self::Grid,
        Self::Coords,
        Self::Altitude,
    ];

    pub const fn raw_value(self) -> &'static str {
        match self {
            Self::Path => "path",
            Self::Sender => "sender",
            Self::Hops => "hops",
            Self::Snr => "snr",
            Self::Rssi => "rssi",
            Self::LastHop => "lastHop",
            Self::LastHopName => "lastHopName",
            Self::FirstHop => "firstHop",
            Self::FirstHopName => "firstHopName",
            Self::MsgTime => "msgTime",
            Self::Arrivals => "arrivals",
            Self::Time => "time",
            Self::Utc => "utc",
            Self::Date => "date",
            Self::Battery => "battery",
            Self::Voltage => "voltage",
            Self::Region => "region",
            Self::Grid => "grid",
            Self::Coords => "coords",
            Self::Altitude => "altitude",
        }
    }

    pub fn from_raw(raw: &str) -> Option<Self> {
        Self::ALL.into_iter().find(|t| t.raw_value() == raw)
    }

    pub fn from_raw_case_insensitive(raw: &str) -> Option<Self> {
        Self::ALL
            .into_iter()
            .find(|t| t.raw_value().eq_ignore_ascii_case(raw))
    }

    pub fn placeholder(self) -> String {
        format!("{{{}}}", self.raw_value())
    }

    pub const fn requires_path(self) -> bool {
        matches!(
            self,
            Self::Path
                | Self::Hops
                | Self::LastHop
                | Self::LastHopName
                | Self::FirstHop
                | Self::FirstHopName
        )
    }

    pub const fn requires_message_context(self) -> bool {
        matches!(
            self,
            Self::Path
                | Self::Sender
                | Self::Hops
                | Self::Snr
                | Self::Rssi
                | Self::LastHop
                | Self::LastHopName
                | Self::FirstHop
                | Self::FirstHopName
                | Self::MsgTime
                | Self::Arrivals
        )
    }

    pub const fn requires_location(self) -> bool {
        matches!(self, Self::Grid | Self::Coords | Self::Altitude)
    }

    pub const fn requires_battery(self) -> bool {
        matches!(self, Self::Battery | Self::Voltage)
    }

    pub const fn uses_current_time(self) -> bool {
        matches!(self, Self::Time | Self::Utc | Self::Date)
    }

    pub fn available_for(kind: QuickReplyCodecTemplateKind) -> Vec<Self> {
        match kind {
            QuickReplyCodecTemplateKind::QuickMessage => Self::QUICK_MESSAGE_TOKENS.to_vec(),
            QuickReplyCodecTemplateKind::MessageReply => Self::ALL.to_vec(),
        }
    }

    pub fn token_groups(kind: QuickReplyCodecTemplateKind) -> Vec<Vec<Self>> {
        let time = vec![Self::Time, Self::Utc, Self::Date];
        let radio = vec![Self::Battery, Self::Voltage, Self::Region];
        let location = vec![Self::Grid, Self::Coords, Self::Altitude];
        match kind {
            QuickReplyCodecTemplateKind::QuickMessage => vec![time, radio, location],
            QuickReplyCodecTemplateKind::MessageReply => vec![
                vec![
                    Self::Path,
                    Self::Sender,
                    Self::Hops,
                    Self::Snr,
                    Self::Rssi,
                    Self::LastHop,
                    Self::LastHopName,
                    Self::FirstHop,
                    Self::FirstHopName,
                    Self::MsgTime,
                    Self::Arrivals,
                ],
                time,
                radio,
                location,
            ],
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct QuickReplyTokenMetadata {
    pub token: QuickReplyCodecToken,
    pub raw_value: String,
    pub placeholder: String,
    pub requires_path: bool,
    pub requires_message_context: bool,
    pub requires_location: bool,
    pub requires_battery: bool,
    pub uses_current_time: bool,
}

impl From<QuickReplyCodecToken> for QuickReplyTokenMetadata {
    fn from(token: QuickReplyCodecToken) -> Self {
        Self {
            token,
            raw_value: token.raw_value().to_owned(),
            placeholder: token.placeholder(),
            requires_path: token.requires_path(),
            requires_message_context: token.requires_message_context(),
            requires_location: token.requires_location(),
            requires_battery: token.requires_battery(),
            uses_current_time: token.uses_current_time(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum QuickReplySegment {
    Text { value: String },
    Token { value: QuickReplyCodecToken },
}

impl QuickReplySegment {
    pub fn text(value: impl Into<String>) -> Self {
        Self::Text {
            value: value.into(),
        }
    }

    pub const fn token(value: QuickReplyCodecToken) -> Self {
        Self::Token { value }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct QuickReplyTemplate {
    pub id: String,
    pub kind: QuickReplyCodecTemplateKind,
    pub segments: Vec<QuickReplySegment>,
}

impl QuickReplyTemplate {
    pub fn new(
        id: impl Into<String>,
        kind: Option<QuickReplyCodecTemplateKind>,
        segments: Vec<QuickReplySegment>,
    ) -> Self {
        let inferred = kind.unwrap_or_else(|| Self::infer_kind(&segments));
        Self {
            id: id.into(),
            kind: inferred,
            segments,
        }
    }

    pub fn infer_kind(segments: &[QuickReplySegment]) -> QuickReplyCodecTemplateKind {
        let needs_message_context = segments.iter().any(|seg| {
            matches!(seg, QuickReplySegment::Token { value } if value.requires_message_context())
        });
        if needs_message_context {
            QuickReplyCodecTemplateKind::MessageReply
        } else {
            QuickReplyCodecTemplateKind::QuickMessage
        }
    }

    pub fn has_context_tokens(&self) -> bool {
        self.segments
            .iter()
            .any(|seg| matches!(seg, QuickReplySegment::Token { .. }))
    }

    pub fn tokens(&self) -> Vec<QuickReplyCodecToken> {
        let mut seen = HashSet::new();
        let mut out = Vec::new();
        for seg in &self.segments {
            if let QuickReplySegment::Token { value } = seg
                && seen.insert(*value)
            {
                out.push(*value);
            }
        }
        out
    }

    pub fn requires_path(&self) -> bool {
        self.segments
            .iter()
            .any(|seg| matches!(seg, QuickReplySegment::Token { value } if value.requires_path()))
    }

    pub fn requires_location(&self) -> bool {
        self.segments.iter().any(
            |seg| matches!(seg, QuickReplySegment::Token { value } if value.requires_location()),
        )
    }

    pub fn requires_battery(&self) -> bool {
        self.segments.iter().any(
            |seg| matches!(seg, QuickReplySegment::Token { value } if value.requires_battery()),
        )
    }

    pub fn uses_current_time(&self) -> bool {
        self.segments.iter().any(
            |seg| matches!(seg, QuickReplySegment::Token { value } if value.uses_current_time()),
        )
    }

    pub fn is_empty(&self) -> bool {
        self.segments.iter().all(|seg| match seg {
            QuickReplySegment::Token { .. } => false,
            QuickReplySegment::Text { value } => value.trim().is_empty(),
        })
    }

    pub fn plain_text(&self) -> String {
        let mut out = String::new();
        for seg in &self.segments {
            if let QuickReplySegment::Text { value } = seg {
                out.push_str(value);
            }
        }
        out
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct QuickRepliesPreferences {
    pub templates: Vec<QuickReplyTemplate>,
    pub path_format: QuickReplyPathFormat,
}

impl QuickRepliesPreferences {
    pub fn legacy_ack_signal_segments() -> Vec<QuickReplySegment> {
        vec![
            QuickReplySegment::text("ack "),
            QuickReplySegment::token(QuickReplyCodecToken::Path),
            QuickReplySegment::text(" ("),
            QuickReplySegment::token(QuickReplyCodecToken::Hops),
            QuickReplySegment::text(", "),
            QuickReplySegment::token(QuickReplyCodecToken::Snr),
            QuickReplySegment::text(")"),
        ]
    }

    pub fn default_templates() -> Vec<QuickReplyTemplate> {
        vec![
            QuickReplyTemplate {
                id: ACK_PATH_TEMPLATE_ID.to_owned(),
                kind: QuickReplyCodecTemplateKind::MessageReply,
                segments: vec![
                    QuickReplySegment::text("ack, "),
                    QuickReplySegment::token(QuickReplyCodecToken::Path),
                ],
            },
            QuickReplyTemplate {
                id: ACK_SIGNAL_TEMPLATE_ID.to_owned(),
                kind: QuickReplyCodecTemplateKind::MessageReply,
                segments: vec![
                    QuickReplySegment::text("ack. "),
                    QuickReplySegment::token(QuickReplyCodecToken::Hops),
                    QuickReplySegment::text(", "),
                    QuickReplySegment::token(QuickReplyCodecToken::Snr),
                ],
            },
            QuickReplyTemplate {
                id: HEARD_VIA_TEMPLATE_ID.to_owned(),
                kind: QuickReplyCodecTemplateKind::MessageReply,
                segments: vec![
                    QuickReplySegment::token(QuickReplyCodecToken::Sender),
                    QuickReplySegment::text(" heard via "),
                    QuickReplySegment::token(QuickReplyCodecToken::LastHop),
                ],
            },
            QuickReplyTemplate {
                id: QUICK_TEST_TEMPLATE_ID.to_owned(),
                kind: QuickReplyCodecTemplateKind::QuickMessage,
                segments: vec![QuickReplySegment::text("test")],
            },
        ]
    }

    pub fn replacing_unmodified_ack_signal_template(&self) -> Self {
        let replacement = Self::default_templates()
            .into_iter()
            .find(|t| t.id == ACK_SIGNAL_TEMPLATE_ID);
        let Some(replacement) = replacement else {
            return self.clone();
        };
        let legacy = Self::legacy_ack_signal_segments();
        let mut updated = self.clone();
        for template in &mut updated.templates {
            if template.id.eq_ignore_ascii_case(ACK_SIGNAL_TEMPLATE_ID)
                && template.segments == legacy
            {
                *template = replacement;
                break;
            }
        }
        updated
    }
}

impl Default for QuickRepliesPreferences {
    fn default() -> Self {
        Self {
            templates: Self::default_templates(),
            path_format: QuickReplyPathFormat::default(),
        }
    }
}

// ---------------------------------------------------------------------------
// QuickReplyTextCodec
// ---------------------------------------------------------------------------

pub fn format_quick_reply_for_editor(segments: &[QuickReplySegment]) -> String {
    let mut out = String::new();
    for seg in segments {
        match seg {
            QuickReplySegment::Text { value } => out.push_str(value),
            QuickReplySegment::Token { value } => {
                out.push('{');
                out.push_str(value.raw_value());
                out.push('}');
            }
        }
    }
    out
}

pub fn parse_quick_reply_text(
    text: &str,
    allowed_tokens: Option<&[QuickReplyCodecToken]>,
) -> Vec<QuickReplySegment> {
    let allowed_set: Option<HashSet<QuickReplyCodecToken>> = allowed_tokens.and_then(|tokens| {
        if tokens.len() == QuickReplyCodecToken::ALL.len() {
            let set: HashSet<QuickReplyCodecToken> = tokens.iter().copied().collect();
            if set.len() == QuickReplyCodecToken::ALL.len() {
                None
            } else {
                Some(set)
            }
        } else {
            Some(tokens.iter().copied().collect())
        }
    });

    let mut segments: Vec<QuickReplySegment> = Vec::new();
    let mut literal = String::new();
    let bytes = text.as_bytes();
    let mut cursor = 0usize;

    let flush_literal = |segments: &mut Vec<QuickReplySegment>, literal: &mut String| {
        if literal.is_empty() {
            return;
        }
        if let Some(QuickReplySegment::Text { value }) = segments.last_mut() {
            value.push_str(literal);
            literal.clear();
        } else {
            segments.push(QuickReplySegment::Text {
                value: std::mem::take(literal),
            });
        }
    };

    while cursor < text.len() {
        if bytes[cursor] == b'{'
            && let Some(rel_close) = text[cursor + 1..].find('}')
        {
            let candidate = &text[cursor + 1..cursor + 1 + rel_close];
            if let Some(token) = QuickReplyCodecToken::from_raw_case_insensitive(candidate)
                && allowed_set
                    .as_ref()
                    .is_none_or(|allowed| allowed.contains(&token))
            {
                flush_literal(&mut segments, &mut literal);
                segments.push(QuickReplySegment::Token { value: token });
                cursor += 1 + rel_close + 1;
                continue;
            }
        }
        let ch = text[cursor..].chars().next().expect("valid UTF-8 char");
        literal.push(ch);
        cursor += ch.len_utf8();
    }

    flush_literal(&mut segments, &mut literal);
    segments
}

// ---------------------------------------------------------------------------
// Forward-compatible JSON codec for QuickRepliesPreferences & QuickReplyTemplate
// ---------------------------------------------------------------------------

pub fn encode_quick_reply_template_json(template: &QuickReplyTemplate) -> String {
    serde_json::to_string(&template_to_json_value(template)).expect("valid JSON")
}

pub fn decode_quick_reply_template_json(raw: &str) -> Option<QuickReplyTemplate> {
    let val: Value = serde_json::from_str(raw).ok()?;
    template_from_json_value(&val)
}

pub fn encode_quick_replies_preferences_json(prefs: &QuickRepliesPreferences) -> String {
    let mut obj = Map::new();
    obj.insert(
        "pathFormat".to_owned(),
        path_format_to_json_value(&prefs.path_format),
    );
    obj.insert(
        "templates".to_owned(),
        Value::Array(prefs.templates.iter().map(template_to_json_value).collect()),
    );
    serde_json::to_string(&Value::Object(obj)).expect("valid JSON")
}

pub fn decode_quick_replies_preferences_json(raw: &str) -> Option<QuickRepliesPreferences> {
    let val: Value = serde_json::from_str(raw).ok()?;
    let obj = val.as_object()?;

    let path_format = obj
        .get("pathFormat")
        .and_then(path_format_from_json_value)
        .unwrap_or_default();

    let templates = match obj.get("templates").and_then(Value::as_array) {
        Some(arr) => arr.iter().filter_map(template_from_json_value).collect(),
        None => QuickRepliesPreferences::default_templates(),
    };

    Some(QuickRepliesPreferences {
        templates,
        path_format,
    })
}

fn path_format_to_json_value(fmt: &QuickReplyPathFormat) -> Value {
    let mut obj = Map::new();
    obj.insert(
        "separator".to_owned(),
        Value::String(fmt.separator.raw_value().to_owned()),
    );
    obj.insert("uppercaseHex".to_owned(), Value::Bool(fmt.uppercase_hex));
    obj.insert(
        "zeroHopStyle".to_owned(),
        Value::String(fmt.zero_hop_style.raw_value().to_owned()),
    );
    Value::Object(obj)
}

fn path_format_from_json_value(val: &Value) -> Option<QuickReplyPathFormat> {
    let obj = val.as_object()?;
    let defaults = QuickReplyPathFormat::default();
    let separator = obj
        .get("separator")
        .and_then(Value::as_str)
        .and_then(QuickReplyCodecPathSeparator::from_raw)
        .unwrap_or(defaults.separator);
    let uppercase_hex = obj
        .get("uppercaseHex")
        .and_then(Value::as_bool)
        .unwrap_or(defaults.uppercase_hex);
    let zero_hop_style = obj
        .get("zeroHopStyle")
        .and_then(Value::as_str)
        .and_then(QuickReplyCodecZeroHopStyle::from_raw)
        .unwrap_or(defaults.zero_hop_style);
    Some(QuickReplyPathFormat {
        separator,
        uppercase_hex,
        zero_hop_style,
    })
}

fn segment_to_json_value(segment: &QuickReplySegment) -> Value {
    let mut obj = Map::new();
    match segment {
        QuickReplySegment::Text { value } => {
            obj.insert("type".to_owned(), Value::String("text".to_owned()));
            obj.insert("value".to_owned(), Value::String(value.clone()));
        }
        QuickReplySegment::Token { value } => {
            obj.insert("type".to_owned(), Value::String("token".to_owned()));
            obj.insert(
                "value".to_owned(),
                Value::String(value.raw_value().to_owned()),
            );
        }
    }
    Value::Object(obj)
}

fn segment_from_json_value(val: &Value) -> Option<QuickReplySegment> {
    let obj = val.as_object()?;
    let kind = obj.get("type")?.as_str()?;
    let raw_value = obj.get("value")?.as_str()?;
    match kind {
        "text" => Some(QuickReplySegment::text(raw_value)),
        "token" => QuickReplyCodecToken::from_raw(raw_value).map(QuickReplySegment::token),
        _ => None,
    }
}

fn template_to_json_value(template: &QuickReplyTemplate) -> Value {
    let mut obj = Map::new();
    obj.insert("id".to_owned(), Value::String(template.id.clone()));
    obj.insert(
        "kind".to_owned(),
        Value::String(template.kind.raw_value().to_owned()),
    );
    obj.insert(
        "segments".to_owned(),
        Value::Array(
            template
                .segments
                .iter()
                .map(segment_to_json_value)
                .collect(),
        ),
    );
    Value::Object(obj)
}

fn template_from_json_value(val: &Value) -> Option<QuickReplyTemplate> {
    let obj = val.as_object()?;
    let raw_id = obj.get("id")?.as_str()?;
    let uuid_bytes = parse_uuid(raw_id)?;
    let normalized_id = format_uuid_upper(&uuid_bytes);

    let segments_arr = obj.get("segments")?.as_array()?;
    let mut segments = Vec::with_capacity(segments_arr.len());
    for seg_val in segments_arr {
        segments.push(segment_from_json_value(seg_val)?);
    }

    let kind = match obj.get("kind") {
        None | Some(Value::Null) => QuickReplyTemplate::infer_kind(&segments),
        Some(other) => QuickReplyCodecTemplateKind::from_raw(other.as_str()?)?,
    };

    Some(QuickReplyTemplate {
        id: normalized_id,
        kind,
        segments,
    })
}

// ---------------------------------------------------------------------------
// QuickReplyContext & QuickReplyResolver
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct QuickReplyContext {
    pub has_message_context: bool,
    pub sender_name: Option<String>,
    pub path_hops: Vec<String>,
    pub is_zero_hop: bool,
    pub is_path_unavailable: bool,
    pub snr: Option<f64>,
    pub rssi: Option<i32>,
    pub message_received_at_unix_seconds: Option<i64>,
    pub message_received_at_utc_offset_seconds: Option<i32>,
    pub arrival_count: Option<i32>,
    pub first_hop_name: Option<String>,
    pub last_hop_name: Option<String>,
    pub has_connected_radio: bool,
    pub battery_percent: Option<i32>,
    pub battery_voltage: Option<f64>,
    pub region: Option<String>,
    pub latitude: Option<f64>,
    pub longitude: Option<f64>,
    pub altitude_meters: Option<f64>,
    pub now_unix_seconds: i64,
    pub now_utc_offset_seconds: i32,
    pub measurement_system: MeasurementSystem,
}

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct QuickReplyRoutingInput {
    pub sender_name: Option<String>,
    pub is_flood_routed: bool,
    pub path_hops: Vec<String>,
    pub is_zero_hop: bool,
    pub is_path_unavailable: bool,
    pub snr: Option<f64>,
    pub rssi: Option<i32>,
    pub message_received_at_unix_seconds: Option<i64>,
    pub message_received_at_utc_offset_seconds: Option<i32>,
    pub arrival_count: Option<i32>,
    pub first_hop_name: Option<String>,
    pub last_hop_name: Option<String>,
}

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct QuickReplyEnvironmentInput {
    pub has_connected_radio: bool,
    pub battery_percent: Option<i32>,
    pub battery_voltage: Option<f64>,
    pub region: Option<String>,
    pub latitude: Option<f64>,
    pub longitude: Option<f64>,
    pub altitude_meters: Option<f64>,
    pub now_unix_seconds: i64,
    pub now_utc_offset_seconds: i32,
    pub measurement_system: MeasurementSystem,
}

impl Default for QuickReplyEnvironmentInput {
    fn default() -> Self {
        Self {
            has_connected_radio: false,
            battery_percent: None,
            battery_voltage: None,
            region: None,
            latitude: None,
            longitude: None,
            altitude_meters: None,
            now_unix_seconds: 0,
            now_utc_offset_seconds: 0,
            measurement_system: MeasurementSystem::Metric,
        }
    }
}

impl QuickReplyContext {
    /// Gates path availability on flood routing so direct-routed packets are never
    /// misclassified as 0-hop flood arrivals or formatted with unconsumed forward hops.
    pub fn from_routing(routing: QuickReplyRoutingInput, env: QuickReplyEnvironmentInput) -> Self {
        let path_available = routing.is_flood_routed && !routing.is_path_unavailable;
        let has_resolved_hops = path_available && !routing.is_zero_hop;
        Self {
            has_message_context: true,
            sender_name: routing.sender_name,
            path_hops: if path_available {
                routing.path_hops
            } else {
                Vec::new()
            },
            is_zero_hop: path_available && routing.is_zero_hop,
            is_path_unavailable: !path_available,
            snr: routing.snr,
            rssi: routing.rssi,
            message_received_at_unix_seconds: routing.message_received_at_unix_seconds,
            message_received_at_utc_offset_seconds: routing.message_received_at_utc_offset_seconds,
            arrival_count: routing.arrival_count,
            first_hop_name: if has_resolved_hops {
                routing.first_hop_name
            } else {
                None
            },
            last_hop_name: if has_resolved_hops {
                routing.last_hop_name
            } else {
                None
            },
            has_connected_radio: env.has_connected_radio,
            battery_percent: env.battery_percent,
            battery_voltage: env.battery_voltage,
            region: env.region,
            latitude: env.latitude,
            longitude: env.longitude,
            altitude_meters: env.altitude_meters,
            now_unix_seconds: env.now_unix_seconds,
            now_utc_offset_seconds: env.now_utc_offset_seconds,
            measurement_system: env.measurement_system,
        }
    }

    pub fn standalone(env: QuickReplyEnvironmentInput) -> Self {
        Self {
            has_message_context: false,
            sender_name: None,
            path_hops: Vec::new(),
            is_zero_hop: false,
            is_path_unavailable: true,
            snr: None,
            rssi: None,
            message_received_at_unix_seconds: None,
            message_received_at_utc_offset_seconds: None,
            arrival_count: None,
            first_hop_name: None,
            last_hop_name: None,
            has_connected_radio: env.has_connected_radio,
            battery_percent: env.battery_percent,
            battery_voltage: env.battery_voltage,
            region: env.region,
            latitude: env.latitude,
            longitude: env.longitude,
            altitude_meters: env.altitude_meters,
            now_unix_seconds: env.now_unix_seconds,
            now_utc_offset_seconds: env.now_utc_offset_seconds,
            measurement_system: env.measurement_system,
        }
    }

    /// Preview/sample context matching `QuickReplyDisplay.sampleContext(for:)` across Apple & Android.
    /// Sample local time is 2026-06-15 14:30 (received at 14:28) in the caller's UTC offset.
    pub fn sample(
        kind: QuickReplyCodecTemplateKind,
        utc_offset_seconds: i32,
        measurement_system: MeasurementSystem,
    ) -> Self {
        // 2026-06-15T14:30:00Z = 1_781_533_800; subtract utc_offset so local wall-clock is 14:30.
        let sample_now_utc = 1_781_533_800_i64 - i64::from(utc_offset_seconds);
        let sample_received_utc = sample_now_utc - 120;
        let env = QuickReplyEnvironmentInput {
            has_connected_radio: true,
            battery_percent: Some(84),
            battery_voltage: Some(4.05),
            region: Some("#us-west".to_owned()),
            latitude: Some(37.7749),
            longitude: Some(-122.4194),
            altitude_meters: Some(420.0),
            now_unix_seconds: sample_now_utc,
            now_utc_offset_seconds: utc_offset_seconds,
            measurement_system,
        };
        match kind {
            QuickReplyCodecTemplateKind::QuickMessage => Self::standalone(env),
            QuickReplyCodecTemplateKind::MessageReply => Self {
                has_message_context: true,
                sender_name: Some("Alex".to_owned()),
                path_hops: vec![
                    "2B".to_owned(),
                    "2E".to_owned(),
                    "8B".to_owned(),
                    "A2".to_owned(),
                ],
                is_zero_hop: false,
                is_path_unavailable: false,
                snr: Some(8.5),
                rssi: Some(-94),
                message_received_at_unix_seconds: Some(sample_received_utc),
                message_received_at_utc_offset_seconds: Some(utc_offset_seconds),
                arrival_count: Some(3),
                first_hop_name: Some("Ridge".to_owned()),
                last_hop_name: Some("Summit".to_owned()),
                has_connected_radio: env.has_connected_radio,
                battery_percent: env.battery_percent,
                battery_voltage: env.battery_voltage,
                region: env.region,
                latitude: env.latitude,
                longitude: env.longitude,
                altitude_meters: env.altitude_meters,
                now_unix_seconds: env.now_unix_seconds,
                now_utc_offset_seconds: env.now_utc_offset_seconds,
                measurement_system: env.measurement_system,
            },
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum QuickReplyResolution {
    Resolved {
        text: String,
    },
    Unavailable {
        missing_token: Option<QuickReplyCodecToken>,
    },
}

impl QuickReplyResolution {
    pub fn text(&self) -> Option<&str> {
        match self {
            Self::Resolved { text } => Some(text.as_str()),
            Self::Unavailable { .. } => None,
        }
    }
}

pub fn quick_reply_token_metadata(token: QuickReplyCodecToken) -> QuickReplyTokenMetadata {
    QuickReplyTokenMetadata::from(token)
}

pub fn all_quick_reply_tokens() -> Vec<QuickReplyCodecToken> {
    QuickReplyCodecToken::ALL.to_vec()
}

pub fn available_quick_reply_tokens(
    kind: QuickReplyCodecTemplateKind,
) -> Vec<QuickReplyCodecToken> {
    QuickReplyCodecToken::available_for(kind)
}

pub fn default_quick_replies_preferences() -> QuickRepliesPreferences {
    QuickRepliesPreferences::default()
}

pub fn make_quick_reply_context_from_routing(
    routing: QuickReplyRoutingInput,
    environment: QuickReplyEnvironmentInput,
) -> QuickReplyContext {
    QuickReplyContext::from_routing(routing, environment)
}

pub fn make_standalone_quick_reply_context(
    environment: QuickReplyEnvironmentInput,
) -> QuickReplyContext {
    QuickReplyContext::standalone(environment)
}

pub fn sample_quick_reply_context(
    kind: QuickReplyCodecTemplateKind,
    utc_offset_seconds: i32,
    measurement_system: MeasurementSystem,
) -> QuickReplyContext {
    QuickReplyContext::sample(kind, utc_offset_seconds, measurement_system)
}

pub fn resolve_quick_reply(
    template: &QuickReplyTemplate,
    context: &QuickReplyContext,
    format: QuickReplyPathFormat,
) -> Option<String> {
    match resolve_quick_reply_detailed(template, context, format) {
        QuickReplyResolution::Resolved { text } => Some(text),
        QuickReplyResolution::Unavailable { .. } => None,
    }
}

pub fn resolve_quick_reply_detailed(
    template: &QuickReplyTemplate,
    context: &QuickReplyContext,
    format: QuickReplyPathFormat,
) -> QuickReplyResolution {
    resolve_quick_reply_segments_detailed(&template.segments, context, format)
}

pub fn resolve_quick_reply_segments_detailed(
    segments: &[QuickReplySegment],
    context: &QuickReplyContext,
    format: QuickReplyPathFormat,
) -> QuickReplyResolution {
    let mut output = String::new();
    for segment in segments {
        match segment {
            QuickReplySegment::Text { value } => output.push_str(value),
            QuickReplySegment::Token { value } => {
                let Some(resolved) = resolve_token(*value, context, format) else {
                    return QuickReplyResolution::Unavailable {
                        missing_token: Some(*value),
                    };
                };
                output.push_str(&resolved);
            }
        }
    }
    let trimmed = output.trim();
    if trimmed.is_empty() {
        QuickReplyResolution::Unavailable {
            missing_token: None,
        }
    } else {
        QuickReplyResolution::Resolved {
            text: trimmed.to_owned(),
        }
    }
}

fn resolve_token(
    token: QuickReplyCodecToken,
    context: &QuickReplyContext,
    format: QuickReplyPathFormat,
) -> Option<String> {
    if token.requires_message_context() {
        resolve_message_token(token, context, format)
    } else {
        resolve_shared_token(token, context)
    }
}

fn resolve_message_token(
    token: QuickReplyCodecToken,
    context: &QuickReplyContext,
    format: QuickReplyPathFormat,
) -> Option<String> {
    if !context.has_message_context {
        return None;
    }
    match token {
        QuickReplyCodecToken::Path => resolve_path(context, format),
        QuickReplyCodecToken::Hops => {
            if context.is_path_unavailable {
                return None;
            }
            let count = if context.is_zero_hop || context.path_hops.is_empty() {
                0
            } else {
                context.path_hops.len()
            };
            Some(format_hop_count(count))
        }
        QuickReplyCodecToken::FirstHop => resolve_single_hop(
            context.path_hops.first().map(String::as_str),
            context,
            format,
        ),
        QuickReplyCodecToken::LastHop => resolve_single_hop(
            context.path_hops.last().map(String::as_str),
            context,
            format,
        ),
        QuickReplyCodecToken::FirstHopName => resolve_named_hop(
            context.first_hop_name.as_deref(),
            context.path_hops.first().map(String::as_str),
            context,
            format,
        ),
        QuickReplyCodecToken::LastHopName => resolve_named_hop(
            context.last_hop_name.as_deref(),
            context.path_hops.last().map(String::as_str),
            context,
            format,
        ),
        QuickReplyCodecToken::Sender => {
            let trimmed = trimmed_non_empty(context.sender_name.as_deref())?;
            Some(format!("@[{trimmed}]"))
        }
        QuickReplyCodecToken::Snr => {
            let snr = context.snr.filter(|v| v.is_finite())?;
            format_snr(snr)
        }
        QuickReplyCodecToken::Rssi => context.rssi.map(|rssi| format!("{rssi} dBm")),
        QuickReplyCodecToken::MsgTime => {
            let ts = context.message_received_at_unix_seconds?;
            let offset = context
                .message_received_at_utc_offset_seconds
                .unwrap_or(context.now_utc_offset_seconds);
            Some(format_clock_time(ts, offset))
        }
        QuickReplyCodecToken::Arrivals => context
            .arrival_count
            .filter(|&c| c > 0)
            .map(|c| c.to_string()),
        _ => None,
    }
}

fn resolve_shared_token(
    token: QuickReplyCodecToken,
    context: &QuickReplyContext,
) -> Option<String> {
    match token {
        QuickReplyCodecToken::Time => Some(format_clock_time(
            context.now_unix_seconds,
            context.now_utc_offset_seconds,
        )),
        QuickReplyCodecToken::Utc => Some(format!(
            "{}Z",
            format_clock_time(context.now_unix_seconds, 0)
        )),
        QuickReplyCodecToken::Date => Some(format_iso_date(
            context.now_unix_seconds,
            context.now_utc_offset_seconds,
        )),
        QuickReplyCodecToken::Battery => context.battery_percent.map(|p| format!("{p}%")),
        QuickReplyCodecToken::Voltage => {
            let v = context.battery_voltage.filter(|v| v.is_finite())?;
            let normalized = if v == 0.0 { 0.0 } else { v };
            Some(format!("{normalized:.2}V"))
        }
        QuickReplyCodecToken::Region => {
            trimmed_non_empty(context.region.as_deref()).map(str::to_owned)
        }
        QuickReplyCodecToken::Grid => {
            let lat = context.latitude?;
            let lon = context.longitude?;
            encode_maidenhead(lat, lon, MaidenheadPrecision::Subsquare)
        }
        QuickReplyCodecToken::Coords => {
            let lat = context.latitude?;
            let lon = context.longitude?;
            if !is_valid_coordinate(lat, lon) {
                return None;
            }
            Some(format!("{lat:.6}, {lon:.6}"))
        }
        QuickReplyCodecToken::Altitude => {
            let meters = context.altitude_meters.filter(|v| v.is_finite())?;
            Some(format_altitude(meters, context.measurement_system))
        }
        _ => None,
    }
}

fn resolve_path(context: &QuickReplyContext, format: QuickReplyPathFormat) -> Option<String> {
    if context.is_path_unavailable {
        return None;
    }
    if context.is_zero_hop || context.path_hops.is_empty() {
        return Some(format.zero_hop_style.wire_text().to_owned());
    }
    let hops: Vec<String> = context
        .path_hops
        .iter()
        .map(|h| format_hex(h, format.uppercase_hex))
        .collect();
    Some(hops.join(format.separator.as_str()))
}

fn resolve_single_hop(
    hop: Option<&str>,
    context: &QuickReplyContext,
    format: QuickReplyPathFormat,
) -> Option<String> {
    if context.is_path_unavailable || context.is_zero_hop {
        return None;
    }
    hop.map(|h| format_hex(h, format.uppercase_hex))
}

fn resolve_named_hop(
    name: Option<&str>,
    fallback_hop: Option<&str>,
    context: &QuickReplyContext,
    format: QuickReplyPathFormat,
) -> Option<String> {
    if context.is_path_unavailable || context.is_zero_hop {
        return None;
    }
    let fallback = fallback_hop?;
    if let Some(resolved_name) = trimmed_non_empty(name) {
        Some(resolved_name.to_owned())
    } else {
        Some(format_hex(fallback, format.uppercase_hex))
    }
}

fn trimmed_non_empty(raw: Option<&str>) -> Option<&str> {
    raw.map(str::trim).filter(|s| !s.is_empty())
}

fn is_valid_coordinate(latitude: f64, longitude: f64) -> bool {
    latitude.is_finite()
        && longitude.is_finite()
        && (MIN_LATITUDE..=MAX_LATITUDE).contains(&latitude)
        && (MIN_LONGITUDE..=MAX_LONGITUDE).contains(&longitude)
}

fn format_hex(hop: &str, uppercase: bool) -> String {
    if uppercase {
        hop.to_ascii_uppercase()
    } else {
        hop.to_ascii_lowercase()
    }
}

fn format_hop_count(count: usize) -> String {
    let label = if count == SINGULAR_HOP_COUNT {
        SINGULAR_HOP_LABEL
    } else {
        PLURAL_HOP_LABEL
    };
    format!("{count} {label}")
}

/// Formats SNR in dB using deterministic half-away-from-zero tenths rounding and `-0.0` normalization.
fn format_snr(snr: f64) -> Option<String> {
    if !snr.is_finite() {
        return None;
    }
    let scaled = snr * SNR_SCALE;
    if !scaled.is_finite() {
        return None;
    }
    let rounded = scaled.round() / SNR_SCALE;
    if rounded == 0.0 {
        return Some("0.0 dB".to_owned());
    }
    if rounded > 0.0 {
        Some(format!("+{rounded:.1} dB"))
    } else {
        Some(format!("{rounded:.1} dB"))
    }
}

fn format_altitude(meters: f64, system: MeasurementSystem) -> String {
    match system {
        MeasurementSystem::Metric => format!("{} m", meters.round() as i64),
        MeasurementSystem::Imperial => {
            let feet = meters / METERS_PER_FOOT;
            format!("{} ft", feet.round() as i64)
        }
    }
}

fn format_clock_time(unix_seconds: i64, utc_offset_seconds: i32) -> String {
    let local = unix_seconds.saturating_add(i64::from(utc_offset_seconds));
    let secs_of_day = local.rem_euclid(86_400);
    let hour = secs_of_day / 3_600;
    let minute = (secs_of_day % 3_600) / 60;
    format!("{hour:02}:{minute:02}")
}

fn format_iso_date(unix_seconds: i64, utc_offset_seconds: i32) -> String {
    let local = unix_seconds.saturating_add(i64::from(utc_offset_seconds));
    let days = local.div_euclid(86_400);
    let (year, month, day) = civil_from_days(days);
    format!("{year:04}-{month:02}-{day:02}")
}

/// Howard Hinnant's proleptic Gregorian calendar conversion from days since 1970-01-01.
fn civil_from_days(days_since_epoch: i64) -> (i64, u32, u32) {
    let z = days_since_epoch + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = (z - era * 146_097) as u64;
    let yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365;
    let y = (yoe as i64) + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let year = y + i64::from(m <= 2);
    (year, m as u32, d as u32)
}
