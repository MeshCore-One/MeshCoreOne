use crate::backup::serde_codecs::uuid_str;
use crate::codec::uuid_v4::UuidBytes;
use QuickReplySegmentDto::{Text, Token};
use QuickReplyToken::{Hops, LastHop, Path, Sender, Snr};
use serde::{Deserialize, Deserializer, Serialize};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum PresetLocationSource {
    #[serde(rename = "location")]
    Location,
    #[serde(rename = "manual")]
    Manual,
}

#[derive(Debug, Clone, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
#[serde(rename_all = "camelCase")]
pub struct PresetLocation {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub administrative_area_code: Option<String>,
    pub country_code: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub county_key: Option<String>,
    pub source: PresetLocationSource,
}

#[derive(Debug, Clone, PartialEq, Eq, Hash, Default, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
#[serde(tag = "kind", content = "languageCode")]
pub enum TranslationTargetPreference {
    #[default]
    #[serde(rename = "matchAppLanguage")]
    MatchAppLanguage,
    #[serde(rename = "systemOverlay")]
    SystemOverlay,
    #[serde(rename = "language")]
    Language(String),
}

impl TranslationTargetPreference {
    pub fn from_raw_value(raw: &str) -> Self {
        match raw.trim() {
            "" | "app" => Self::MatchAppLanguage,
            "overlay" => Self::SystemOverlay,
            code => Self::Language(code.to_owned()),
        }
    }

    pub fn from_legacy(
        language_raw: Option<&str>,
        use_default_translation_app: Option<bool>,
    ) -> Option<Self> {
        if use_default_translation_app == Some(true) {
            return Some(Self::SystemOverlay);
        }
        match language_raw.map(str::trim) {
            Some("overlay") => Some(Self::SystemOverlay),
            Some("" | "app") => Some(Self::MatchAppLanguage),
            Some(code) => Some(Self::Language(code.to_owned())),
            None if use_default_translation_app == Some(false) => Some(Self::MatchAppLanguage),
            None => None,
        }
    }
}

macro_rules! user_defaults_dto {
    ($( $(#[$attr:meta])* $field:ident : $ty:ty ),* $(,)?) => {
        #[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
        #[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
        #[serde(rename_all = "camelCase")]
        pub struct BackupUserDefaultsDto {
            $(
                $(#[$attr])*
                #[serde(default, skip_serializing_if = "Option::is_none")]
                pub $field: Option<$ty>,
            )*
        }

        impl BackupUserDefaultsDto {
            pub fn restore_missing_into(&self, target: &mut Self) -> bool {
                let mut changed = false;
                $(
                    if target.$field.is_none()
                        && let Some(val) = &self.$field
                    {
                        target.$field = Some(val.clone());
                        changed = true;
                    }
                )*
                changed
            }
        }
    };
}

user_defaults_dto! {
    app_color_scheme_preference: String,
    auto_delete_stale_nodes_days: i64,
    #[serde(rename = "autoPlayGIFs")] auto_play_gifs: bool,
    discovery_sort_order: String,
    dm_direct_attempts: i64,
    dm_flood_attempts: i64,
    frequent_emojis: Vec<String>,
    has_completed_onboarding: bool,
    has_seen_repeater_drag_hint: bool,
    link_previews_auto_resolve_channels: bool,
    #[serde(rename = "linkPreviewsAutoResolveDM")] link_previews_auto_resolve_dm: bool,
    link_previews_enabled: bool,
    live_activity_enabled: bool,
    low_battery_threshold: i64,
    map_clustering_enabled: bool,
    map_color_scheme_preference: String,
    map_filter_main_map: String,
    #[serde(rename = "mapFilterNeighborSNR")] map_filter_neighbor_snr: String,
    map_filter_trace_path: String,
    map_north_locked: bool,
    map_show_grid: bool,
    map_show_labels: bool,
    map_style_selection: String,
    nodes_sort_order: String,
    notification_badge_enabled: bool,
    notification_sound_enabled: bool,
    notify_channel_messages: bool,
    notify_contact_messages: bool,
    notify_low_battery: bool,
    notify_new_contacts: bool,
    notify_new_contacts_contact: bool,
    notify_new_contacts_repeater: bool,
    notify_new_contacts_room: bool,
    notify_reactions: bool,
    notify_room_messages: bool,
    preset_location: PresetLocation,
    quick_replies_preferences: QuickRepliesPreferencesDto,
    recent_emojis: Vec<String>,
    remote_flood_fallback: bool,
    reply_with_quote: bool,
    rx_log_filter: String,
    #[serde(rename = "selectedThemeID")] selected_theme_id: String,
    show_discovered_nodes_on_map: bool,
    show_incoming_heard_count: bool,
    show_incoming_hop_count: bool,
    show_incoming_path: bool,
    show_incoming_region: bool,
    show_incoming_send_time: bool,
    show_inline_images: bool,
    show_map_preview_thumbnails: bool,
    trace_path_view_mode: String,
    translation_offers_enabled: bool,
    translation_target_preference: TranslationTargetPreference,
}

const fn default_template_id(idx: u8) -> [u8; 16] {
    [
        0xA1, 0xE0, 0xB4, 0xC2, 0x10, idx, 0x4D, 0x8E, 0x9A, 0x11, 0, 0, 0, 0, 0, idx,
    ]
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum QuickReplyPathSeparator {
    #[serde(rename = "comma")]
    Comma,
    #[serde(rename = "arrow")]
    Arrow,
    #[serde(rename = "space")]
    Space,
    #[serde(untagged)]
    Unknown(String),
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum QuickReplyZeroHopStyle {
    #[serde(rename = "direct")]
    Direct,
    #[serde(rename = "zeroHop")]
    ZeroHop,
    #[serde(untagged)]
    Unknown(String),
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
#[serde(rename_all = "camelCase")]
pub struct QuickReplyPathFormatDto {
    pub separator: QuickReplyPathSeparator,
    pub uppercase_hex: bool,
    pub zero_hop_style: QuickReplyZeroHopStyle,
}

impl Default for QuickReplyPathFormatDto {
    fn default() -> Self {
        Self {
            separator: QuickReplyPathSeparator::Comma,
            uppercase_hex: true,
            zero_hop_style: QuickReplyZeroHopStyle::Direct,
        }
    }
}

#[derive(Deserialize)]
#[serde(untagged)]
enum Tolerant<T> {
    Valid(T),
    Invalid(serde::de::IgnoredAny),
}

impl<T> Tolerant<T> {
    fn into_option(self) -> Option<T> {
        match self {
            Self::Valid(v) => Some(v),
            Self::Invalid(_) => None,
        }
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct RawQuickReplyPathFormatDto {
    #[serde(default)]
    separator: Option<Tolerant<QuickReplyPathSeparator>>,
    #[serde(default)]
    uppercase_hex: Option<Tolerant<bool>>,
    #[serde(default)]
    zero_hop_style: Option<Tolerant<QuickReplyZeroHopStyle>>,
}

impl<'de> Deserialize<'de> for QuickReplyPathFormatDto {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        let raw = RawQuickReplyPathFormatDto::deserialize(d)?;
        let defaults = Self::default();
        Ok(Self {
            separator: raw
                .separator
                .and_then(Tolerant::into_option)
                .unwrap_or(defaults.separator),
            uppercase_hex: raw
                .uppercase_hex
                .and_then(Tolerant::into_option)
                .unwrap_or(defaults.uppercase_hex),
            zero_hop_style: raw
                .zero_hop_style
                .and_then(Tolerant::into_option)
                .unwrap_or(defaults.zero_hop_style),
        })
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum QuickReplyTemplateKind {
    #[serde(rename = "messageReply")]
    MessageReply,
    #[serde(rename = "quickMessage")]
    QuickMessage,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum QuickReplyToken {
    #[serde(rename = "path")]
    Path,
    #[serde(rename = "sender")]
    Sender,
    #[serde(rename = "hops")]
    Hops,
    #[serde(rename = "snr")]
    Snr,
    #[serde(rename = "rssi")]
    Rssi,
    #[serde(rename = "lastHop")]
    LastHop,
    #[serde(rename = "lastHopName")]
    LastHopName,
    #[serde(rename = "firstHop")]
    FirstHop,
    #[serde(rename = "firstHopName")]
    FirstHopName,
    #[serde(rename = "msgTime")]
    MsgTime,
    #[serde(rename = "arrivals")]
    Arrivals,
    #[serde(rename = "time")]
    Time,
    #[serde(rename = "utc")]
    Utc,
    #[serde(rename = "date")]
    Date,
    #[serde(rename = "battery")]
    Battery,
    #[serde(rename = "voltage")]
    Voltage,
    #[serde(rename = "region")]
    Region,
    #[serde(rename = "grid")]
    Grid,
    #[serde(rename = "coords")]
    Coords,
    #[serde(rename = "altitude")]
    Altitude,
    #[serde(untagged)]
    Unknown(String),
}

impl QuickReplyToken {
    pub const fn requires_message_context(&self) -> bool {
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
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
#[serde(tag = "type", content = "value")]
pub enum QuickReplySegmentDto {
    #[serde(rename = "text")]
    Text(String),
    #[serde(rename = "token")]
    Token(QuickReplyToken),
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
#[serde(rename_all = "camelCase")]
pub struct QuickReplyTemplateDto {
    #[serde(with = "uuid_str")]
    pub id: UuidBytes,
    pub kind: QuickReplyTemplateKind,
    pub segments: Vec<QuickReplySegmentDto>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct RawQuickReplyTemplateDto {
    #[serde(with = "uuid_str")]
    id: UuidBytes,
    #[serde(default)]
    kind: Option<QuickReplyTemplateKind>,
    segments: Vec<QuickReplySegmentDto>,
}

impl<'de> Deserialize<'de> for QuickReplyTemplateDto {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        let raw = RawQuickReplyTemplateDto::deserialize(d)?;
        let kind = raw.kind.unwrap_or_else(|| {
            if raw.segments.iter().any(
                |s| matches!(s, QuickReplySegmentDto::Token(tok) if tok.requires_message_context()),
            ) {
                QuickReplyTemplateKind::MessageReply
            } else {
                QuickReplyTemplateKind::QuickMessage
            }
        });
        Ok(Self {
            id: raw.id,
            kind,
            segments: raw.segments,
        })
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
#[serde(rename_all = "camelCase")]
pub struct QuickRepliesPreferencesDto {
    pub path_format: QuickReplyPathFormatDto,
    pub templates: Vec<QuickReplyTemplateDto>,
}

impl QuickRepliesPreferencesDto {
    pub fn default_templates() -> Vec<QuickReplyTemplateDto> {
        let mk = |idx, kind, segments| QuickReplyTemplateDto {
            id: default_template_id(idx),
            kind,
            segments,
        };
        vec![
            mk(
                1,
                QuickReplyTemplateKind::MessageReply,
                vec![Text("ack, ".to_owned()), Token(Path)],
            ),
            mk(
                2,
                QuickReplyTemplateKind::MessageReply,
                vec![
                    Text("ack. ".to_owned()),
                    Token(Hops),
                    Text(", ".to_owned()),
                    Token(Snr),
                ],
            ),
            mk(
                3,
                QuickReplyTemplateKind::MessageReply,
                vec![
                    Token(Sender),
                    Text(" heard via ".to_owned()),
                    Token(LastHop),
                ],
            ),
            mk(
                4,
                QuickReplyTemplateKind::QuickMessage,
                vec![Text("test".to_owned())],
            ),
        ]
    }
}

impl Default for QuickRepliesPreferencesDto {
    fn default() -> Self {
        Self {
            path_format: QuickReplyPathFormatDto::default(),
            templates: Self::default_templates(),
        }
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct RawQuickRepliesPreferencesDto {
    #[serde(default)]
    path_format: Option<Tolerant<QuickReplyPathFormatDto>>,
    #[serde(default)]
    templates: Option<Tolerant<Vec<Tolerant<QuickReplyTemplateDto>>>>,
}

impl<'de> Deserialize<'de> for QuickRepliesPreferencesDto {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        let raw = RawQuickRepliesPreferencesDto::deserialize(d)?;
        let path_format = raw
            .path_format
            .and_then(Tolerant::into_option)
            .unwrap_or_default();
        let templates = match raw.templates.and_then(Tolerant::into_option) {
            Some(items) => {
                let raw_was_non_empty = !items.is_empty();
                let valid: Vec<QuickReplyTemplateDto> = items
                    .into_iter()
                    .filter_map(Tolerant::into_option)
                    .collect();
                if raw_was_non_empty && valid.is_empty() {
                    Self::default_templates()
                } else {
                    valid
                }
            }
            None => Self::default_templates(),
        };
        Ok(Self {
            path_format,
            templates,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn quick_replies_all_invalid_non_empty_templates_falls_back_to_defaults() {
        let prefs: QuickRepliesPreferencesDto =
            serde_json::from_str(r#"{"templates":[{"bad":true},"corrupt",42]}"#).unwrap();
        assert_eq!(
            prefs.templates,
            QuickRepliesPreferencesDto::default_templates()
        );
    }

    #[test]
    fn quick_replies_explicit_empty_templates_stays_empty() {
        let prefs: QuickRepliesPreferencesDto =
            serde_json::from_str(r#"{"templates":[]}"#).unwrap();
        assert!(prefs.templates.is_empty());
    }

    #[test]
    fn quick_replies_partial_invalid_templates_keeps_valid_items() {
        let prefs: QuickRepliesPreferencesDto = serde_json::from_str(
            r#"{"templates":[{"bad":true},{"id":"A1E0B4C2-1004-4D8E-9A11-000000000004","kind":"quickMessage","segments":[{"type":"text","value":"hi"}]}]}"#,
        )
        .unwrap();
        assert_eq!(prefs.templates.len(), 1);
        assert_eq!(
            prefs.templates[0].kind,
            QuickReplyTemplateKind::QuickMessage
        );
    }
}
