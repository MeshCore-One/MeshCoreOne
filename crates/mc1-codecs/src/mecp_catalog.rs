//! Embedded 12-locale MECP phrase catalog, `[slot]` formatting, quantity pluralization, and search helpers.

use std::collections::{BTreeMap, HashSet};
use std::sync::OnceLock;

use serde::Deserialize;

use crate::mecp::{
    MECP_ETA_CODE, MECP_WIRE_PREFIX, MecpMessage, MecpSeverity, decode, matches_envelope,
};

pub const MECP_ENGLISH_STEM: &str = "en";
pub const MECP_SIMPLIFIED_CHINESE_STEM: &str = "zh-cn";
pub const MECP_SIMPLIFIED_CHINESE_TAG: &str = "zh-Hans";
pub const MECP_TRADITIONAL_CHINESE_TAG: &str = "zh-Hant";
pub const MECP_SHELTER_CODE: &str = "H07";
pub const MECP_ABSENT_UNKNOWN_CODE: &str = "Unknown code";

pub const MECP_PACK_STEMS: [&str; 12] = [
    "de", "en", "es", "fr", "it", "ko", "nl", "pl", "pt", "ru", "uk", "zh-cn",
];

const UNKNOWN_CODE_UI_KEY: &str = "unknown_code";
const MINUTES_PER_HOUR: i64 = 60;
const MINUTES_PER_DAY: i64 = 1_440;
const SECONDS_PER_MINUTE: i64 = 60;

const LICENSE_LANGUAGES: &str = include_str!("mecp_locales/LICENSE-LANGUAGES");

const RAW_DE: &str = include_str!("mecp_locales/de.json");
const RAW_EN: &str = include_str!("mecp_locales/en.json");
const RAW_ES: &str = include_str!("mecp_locales/es.json");
const RAW_FR: &str = include_str!("mecp_locales/fr.json");
const RAW_IT: &str = include_str!("mecp_locales/it.json");
const RAW_KO: &str = include_str!("mecp_locales/ko.json");
const RAW_NL: &str = include_str!("mecp_locales/nl.json");
const RAW_PL: &str = include_str!("mecp_locales/pl.json");
const RAW_PT: &str = include_str!("mecp_locales/pt.json");
const RAW_RU: &str = include_str!("mecp_locales/ru.json");
const RAW_UK: &str = include_str!("mecp_locales/uk.json");
const RAW_ZH_CN: &str = include_str!("mecp_locales/zh-cn.json");

static PACK_DE: OnceLock<MecpLanguagePack> = OnceLock::new();
static PACK_EN: OnceLock<MecpLanguagePack> = OnceLock::new();
static PACK_ES: OnceLock<MecpLanguagePack> = OnceLock::new();
static PACK_FR: OnceLock<MecpLanguagePack> = OnceLock::new();
static PACK_IT: OnceLock<MecpLanguagePack> = OnceLock::new();
static PACK_KO: OnceLock<MecpLanguagePack> = OnceLock::new();
static PACK_NL: OnceLock<MecpLanguagePack> = OnceLock::new();
static PACK_PL: OnceLock<MecpLanguagePack> = OnceLock::new();
static PACK_PT: OnceLock<MecpLanguagePack> = OnceLock::new();
static PACK_RU: OnceLock<MecpLanguagePack> = OnceLock::new();
static PACK_UK: OnceLock<MecpLanguagePack> = OnceLock::new();
static PACK_ZH_CN: OnceLock<MecpLanguagePack> = OnceLock::new();

#[derive(Debug, Clone, Deserialize)]
struct RawSeverity {
    #[serde(default)]
    local: String,
    #[serde(default)]
    label: String,
}

#[derive(Debug, Clone, Deserialize)]
struct RawCategory {
    #[serde(default)]
    name: String,
    #[serde(default)]
    icon: String,
}

#[derive(Debug, Clone, Deserialize)]
struct RawLanguagePackFile {
    language: String,
    language_name: String,
    language_name_en: String,
    language_name_latin: String,
    flag_emoji: String,
    text_direction: String,
    #[serde(default)]
    severities: BTreeMap<String, RawSeverity>,
    #[serde(default)]
    categories: BTreeMap<String, RawCategory>,
    #[serde(default)]
    codes: BTreeMap<String, String>,
    #[serde(default)]
    ui: BTreeMap<String, String>,
}

#[derive(Debug, Clone)]
pub(crate) struct MecpLanguagePack {
    pub(crate) stem: &'static str,
    pub(crate) language: String,
    pub(crate) language_name: String,
    pub(crate) language_name_en: String,
    pub(crate) language_name_latin: String,
    pub(crate) flag_emoji: String,
    pub(crate) text_direction: String,
    pub(crate) severities: BTreeMap<String, (String, String)>,
    pub(crate) categories: BTreeMap<String, (String, String)>,
    pub(crate) codes: BTreeMap<String, String>,
    pub(crate) ui: BTreeMap<String, String>,
}

impl MecpLanguagePack {
    fn parse(stem: &'static str, raw: &str) -> Self {
        let parsed: RawLanguagePackFile =
            serde_json::from_str(raw).expect("embedded MECP locale pack must be valid JSON");
        let severities = parsed
            .severities
            .into_iter()
            .map(|(k, v)| (k, (v.local, v.label)))
            .collect();
        let categories = parsed
            .categories
            .into_iter()
            .map(|(k, v)| (k, (v.name, v.icon)))
            .collect();
        Self {
            stem,
            language: parsed.language,
            language_name: parsed.language_name,
            language_name_en: parsed.language_name_en,
            language_name_latin: parsed.language_name_latin,
            flag_emoji: parsed.flag_emoji,
            text_direction: parsed.text_direction,
            severities,
            categories,
            codes: parsed.codes,
            ui: parsed.ui,
        }
    }

    fn unknown_code_label(&self) -> Option<&str> {
        self.ui
            .get(UNKNOWN_CODE_UI_KEY)
            .map(String::as_str)
            .filter(|s| !s.is_empty())
    }
}

pub(crate) fn pack_for_stem(stem: &str) -> Option<&'static MecpLanguagePack> {
    match stem {
        "de" => Some(PACK_DE.get_or_init(|| MecpLanguagePack::parse("de", RAW_DE))),
        "en" => Some(PACK_EN.get_or_init(|| MecpLanguagePack::parse("en", RAW_EN))),
        "es" => Some(PACK_ES.get_or_init(|| MecpLanguagePack::parse("es", RAW_ES))),
        "fr" => Some(PACK_FR.get_or_init(|| MecpLanguagePack::parse("fr", RAW_FR))),
        "it" => Some(PACK_IT.get_or_init(|| MecpLanguagePack::parse("it", RAW_IT))),
        "ko" => Some(PACK_KO.get_or_init(|| MecpLanguagePack::parse("ko", RAW_KO))),
        "nl" => Some(PACK_NL.get_or_init(|| MecpLanguagePack::parse("nl", RAW_NL))),
        "pl" => Some(PACK_PL.get_or_init(|| MecpLanguagePack::parse("pl", RAW_PL))),
        "pt" => Some(PACK_PT.get_or_init(|| MecpLanguagePack::parse("pt", RAW_PT))),
        "ru" => Some(PACK_RU.get_or_init(|| MecpLanguagePack::parse("ru", RAW_RU))),
        "uk" => Some(PACK_UK.get_or_init(|| MecpLanguagePack::parse("uk", RAW_UK))),
        "zh-cn" => Some(PACK_ZH_CN.get_or_init(|| MecpLanguagePack::parse("zh-cn", RAW_ZH_CN))),
        _ => None,
    }
}

pub(crate) fn english_pack() -> &'static MecpLanguagePack {
    pack_for_stem(MECP_ENGLISH_STEM).expect("English MECP pack is embedded")
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct MecpLocaleMetadata {
    pub stem: String,
    pub language: String,
    pub language_name: String,
    pub language_name_en: String,
    pub language_name_latin: String,
    pub flag_emoji: String,
    pub text_direction: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct MecpSeverityInfo {
    pub key: String,
    pub local: String,
    pub label: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct MecpCategoryInfo {
    pub id: String,
    pub name: String,
    pub icon: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct MecpCodeEntry {
    pub code: String,
    pub category_id: String,
    pub text: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct MecpPresentedReading {
    pub reading: Option<String>,
    pub display: String,
}

/// Namespace-style facade for the embedded 12-locale MECP phrase catalog.
pub struct MecpCatalog;

impl MecpCatalog {
    pub fn supported_locales() -> Vec<MecpLocaleMetadata> {
        mecp_supported_locales()
    }

    pub fn license_text() -> &'static str {
        mecp_license_text()
    }

    pub fn normalize_locale(preferred_localization: &str) -> &'static str {
        mecp_normalize_locale(preferred_localization)
    }

    pub fn localization_tag(preferred_localization: &str) -> String {
        mecp_localization_tag(preferred_localization)
    }

    pub fn can_read(text: &str) -> bool {
        mecp_can_read(text)
    }

    pub fn render_lines(text: &str, locale: &str) -> Option<Vec<String>> {
        mecp_render_lines(text, locale)
    }

    pub fn render_message_lines(message: &MecpMessage, locale: &str) -> Option<Vec<String>> {
        mecp_render_message_lines(message, locale)
    }

    pub fn reading(text: &str, locale: &str) -> Option<String> {
        mecp_reading(text, locale)
    }

    pub fn display_text(text: &str, locale: &str) -> String {
        mecp_display_text(text, locale)
    }

    pub fn presented_reading(text: &str, locale: &str) -> MecpPresentedReading {
        mecp_presented_reading(text, locale)
    }

    pub fn quantity_line(count: i64, locale: &str) -> String {
        mecp_quantity_line(count, locale)
    }

    pub fn eta_text(minutes: i64, locale: &str) -> String {
        mecp_eta_text(minutes, locale)
    }

    pub fn code_text(code: &str, locale: &str) -> Option<String> {
        mecp_code_text(code, locale)
    }

    pub fn ui_string(key: &str, locale: &str) -> Option<String> {
        mecp_ui_string(key, locale)
    }

    pub fn severity_info(severity: MecpSeverity, locale: &str) -> MecpSeverityInfo {
        mecp_severity_info(severity, locale)
    }

    pub fn category_info(category_id: &str, locale: &str) -> Option<MecpCategoryInfo> {
        mecp_category_info(category_id, locale)
    }

    pub fn all_categories(locale: &str) -> Vec<MecpCategoryInfo> {
        mecp_all_categories(locale)
    }

    pub fn all_codes(locale: &str) -> Vec<MecpCodeEntry> {
        mecp_all_codes(locale)
    }
}

/// Normalizes a locale tag (BCP-47 or POSIX) to one of the 12 embedded pack stems,
/// falling back to `"en"` for unsupported or Traditional Chinese locales.
pub fn mecp_normalize_locale(preferred_localization: &str) -> &'static str {
    let normalized = preferred_localization
        .trim()
        .replace('_', "-")
        .to_ascii_lowercase();
    if normalized.is_empty() {
        return MECP_ENGLISH_STEM;
    }

    let subtags: Vec<&str> = normalized.split('-').filter(|s| !s.is_empty()).collect();
    let Some(&lang) = subtags.first() else {
        return MECP_ENGLISH_STEM;
    };

    if lang == "zh" {
        let is_traditional = subtags[1..]
            .iter()
            .any(|&sub| matches!(sub, "hant" | "tw" | "hk" | "mo"));
        return if is_traditional {
            MECP_ENGLISH_STEM
        } else {
            MECP_SIMPLIFIED_CHINESE_STEM
        };
    }

    match lang {
        "de" => "de",
        "en" => "en",
        "es" => "es",
        "fr" => "fr",
        "it" => "it",
        "ko" => "ko",
        "nl" => "nl",
        "pl" => "pl",
        "pt" => "pt",
        "ru" => "ru",
        "uk" => "uk",
        _ => MECP_ENGLISH_STEM,
    }
}

pub fn mecp_preferred_localization(language: &str, region: &str) -> String {
    let lang = language.trim().to_ascii_lowercase();
    if lang == "zh" {
        let upper = region.trim().to_ascii_uppercase();
        if matches!(upper.as_str(), "TW" | "HK" | "MO") {
            return MECP_TRADITIONAL_CHINESE_TAG.to_owned();
        }
        return MECP_SIMPLIFIED_CHINESE_TAG.to_owned();
    }
    if lang.is_empty() {
        MECP_ENGLISH_STEM.to_owned()
    } else {
        lang
    }
}

pub fn mecp_first_preferred_localization(preferred: &[String]) -> String {
    preferred
        .first()
        .cloned()
        .unwrap_or_else(|| MECP_ENGLISH_STEM.to_owned())
}

pub fn mecp_localization_tag(preferred_localization: &str) -> String {
    let stem = mecp_normalize_locale(preferred_localization);
    if stem == MECP_SIMPLIFIED_CHINESE_STEM {
        MECP_SIMPLIFIED_CHINESE_TAG.to_owned()
    } else {
        stem.to_owned()
    }
}

pub fn mecp_supported_locales() -> Vec<MecpLocaleMetadata> {
    MECP_PACK_STEMS
        .iter()
        .filter_map(|&stem| pack_for_stem(stem))
        .map(|pack| MecpLocaleMetadata {
            stem: pack.stem.to_owned(),
            language: pack.language.clone(),
            language_name: pack.language_name.clone(),
            language_name_en: pack.language_name_en.clone(),
            language_name_latin: pack.language_name_latin.clone(),
            flag_emoji: pack.flag_emoji.clone(),
            text_direction: pack.text_direction.clone(),
        })
        .collect()
}

pub const fn mecp_license_text() -> &'static str {
    LICENSE_LANGUAGES
}

pub fn mecp_can_read(text: &str) -> bool {
    text.starts_with(MECP_WIRE_PREFIX) && matches_envelope(text)
}

fn severity_key(severity: MecpSeverity) -> &'static str {
    match severity {
        MecpSeverity::Mayday => "0",
        MecpSeverity::Urgent => "1",
        MecpSeverity::Safety => "2",
        MecpSeverity::Routine => "3",
    }
}

fn active_pack(locale: &str) -> &'static MecpLanguagePack {
    let stem = mecp_normalize_locale(locale);
    pack_for_stem(stem).unwrap_or_else(english_pack)
}

pub fn mecp_severity_info(severity: MecpSeverity, locale: &str) -> MecpSeverityInfo {
    let key = severity_key(severity);
    let pack = active_pack(locale);
    let english = english_pack();
    let (local, label) = pack
        .severities
        .get(key)
        .or_else(|| english.severities.get(key))
        .cloned()
        .unwrap_or_else(|| {
            (
                crate::mecp::severity_label(severity).to_owned(),
                String::new(),
            )
        });
    MecpSeverityInfo {
        key: key.to_owned(),
        local,
        label,
    }
}

pub fn mecp_category_info(category_id: &str, locale: &str) -> Option<MecpCategoryInfo> {
    let pack = active_pack(locale);
    let english = english_pack();
    let (name, icon) = pack
        .categories
        .get(category_id)
        .or_else(|| english.categories.get(category_id))?;
    Some(MecpCategoryInfo {
        id: category_id.to_owned(),
        name: name.clone(),
        icon: icon.clone(),
    })
}

pub fn mecp_all_categories(locale: &str) -> Vec<MecpCategoryInfo> {
    const CATEGORY_ORDER: [&str; 12] = ["M", "T", "W", "S", "P", "C", "R", "D", "L", "X", "H", "B"];
    CATEGORY_ORDER
        .iter()
        .filter_map(|&id| mecp_category_info(id, locale))
        .collect()
}

pub fn mecp_code_text(code: &str, locale: &str) -> Option<String> {
    let pack = active_pack(locale);
    let english = english_pack();
    pack.codes
        .get(code)
        .or_else(|| english.codes.get(code))
        .cloned()
}

pub fn mecp_all_codes(locale: &str) -> Vec<MecpCodeEntry> {
    let pack = active_pack(locale);
    let english = english_pack();
    english
        .codes
        .keys()
        .map(|code| {
            let text = pack
                .codes
                .get(code)
                .or_else(|| english.codes.get(code))
                .cloned()
                .unwrap_or_default();
            let category_id = code
                .chars()
                .next()
                .map(|c| c.to_string())
                .unwrap_or_default();
            MecpCodeEntry {
                code: code.clone(),
                category_id,
                text,
            }
        })
        .collect()
}

pub fn mecp_ui_string(key: &str, locale: &str) -> Option<String> {
    let pack = active_pack(locale);
    let english = english_pack();
    pack.ui.get(key).or_else(|| english.ui.get(key)).cloned()
}

pub fn mecp_render_lines(input: &str, locale: &str) -> Option<Vec<String>> {
    if !input.starts_with(MECP_WIRE_PREFIX) {
        return None;
    }
    let message = decode(input)?;
    mecp_render_message_lines(&message, locale)
}

pub fn mecp_render_message_lines(message: &MecpMessage, locale: &str) -> Option<Vec<String>> {
    let pack = active_pack(locale);
    let english = english_pack();
    let stem = pack.stem;

    let mut parts: Vec<String> = Vec::new();
    let sev_key = severity_key(message.severity);
    let sev_local = pack
        .severities
        .get(sev_key)
        .map(|(local, _)| local.as_str())
        .filter(|s| !s.is_empty())
        .or_else(|| {
            english
                .severities
                .get(sev_key)
                .map(|(local, _)| local.as_str())
                .filter(|s| !s.is_empty())
        });
    if let Some(label) = sev_local {
        parts.push(label.to_owned());
    }

    for code in &message.codes {
        parts.push(render_code_phrase(code, message, pack, english, stem));
    }

    if let Some(count) = message.person_count {
        parts.push(mecp_quantity_line(count, stem));
    }
    if let Some(hhmm) = &message.timestamp_hhmm {
        parts.push(format_clock_line(hhmm));
    }
    if let Some(tail) = &message.display_tail {
        parts.push(tail.clone());
    }

    if parts.is_empty() { None } else { Some(parts) }
}

pub fn mecp_reading(input: &str, locale: &str) -> Option<String> {
    mecp_render_lines(input, locale).map(|lines| lines.join("\n"))
}

pub fn mecp_display_text(input: &str, locale: &str) -> String {
    mecp_render_lines(input, locale)
        .map(|lines| lines.join(" "))
        .unwrap_or_else(|| input.to_owned())
}

pub fn mecp_presented_reading(input: &str, locale: &str) -> MecpPresentedReading {
    match mecp_render_lines(input, locale) {
        Some(lines) => MecpPresentedReading {
            reading: Some(lines.join("\n")),
            display: lines.join(" "),
        },
        None => MecpPresentedReading {
            reading: None,
            display: input.to_owned(),
        },
    }
}

/// Renders a single MECP code phrase, filling `[slot]` placeholders for `R03` (ETA) and `H07` (shelter count).
fn render_code_phrase(
    code: &str,
    message: &MecpMessage,
    pack: &MecpLanguagePack,
    english: &MecpLanguagePack,
    stem: &str,
) -> String {
    if let Some(template) = pack.codes.get(code).or_else(|| english.codes.get(code)) {
        return fill_slots(template, code, message, stem);
    }
    let unknown = pack
        .unknown_code_label()
        .unwrap_or(MECP_ABSENT_UNKNOWN_CODE);
    format!("{code}: {unknown}")
}

/// Pack slot names are translated (`[time]`, `[Zeit]`, `[시간]`), so slots are located by `[`..`]` position.
fn fill_slots(template: &str, code: &str, message: &MecpMessage, stem: &str) -> String {
    if code == MECP_ETA_CODE
        && let Some(eta) = message.eta_minutes
        && let Some(replaced) = replace_first_bracket_slot(template, &mecp_eta_text(eta, stem))
    {
        return replaced;
    }
    if code == MECP_SHELTER_CODE
        && let Some(count) = message.person_count
        && let Some(replaced) = replace_first_bracket_slot(template, &count.to_string())
    {
        return replaced;
    }
    template.to_owned()
}

fn replace_first_bracket_slot(template: &str, replacement: &str) -> Option<String> {
    let open = template.find('[')?;
    let rel_close = template[open + 1..].find(']')?;
    let close = open + 1 + rel_close;
    let mut out = String::with_capacity(template.len() - (close + 1 - open) + replacement.len());
    out.push_str(&template[..open]);
    out.push_str(replacement);
    out.push_str(&template[close + 1..]);
    Some(out)
}

fn format_clock_line(hhmm: &str) -> String {
    if hhmm.len() >= 4 {
        format!("{}:{}", &hhmm[..2], &hhmm[hhmm.len() - 2..])
    } else {
        hhmm.to_owned()
    }
}

// ---------------------------------------------------------------------------
// Pluralization, person count (`quantity_line`), and ETA duration formatting
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum PluralCategory {
    One,
    Few,
    Many,
    Other,
}

fn plural_category(count: i64, stem: &str) -> PluralCategory {
    match stem {
        "pl" => polish_plural_category(count),
        "ru" | "uk" => east_slavic_plural_category(count),
        "fr" => {
            if count == 0 || count == 1 {
                PluralCategory::One
            } else {
                PluralCategory::Other
            }
        }
        "zh-cn" | "ko" => PluralCategory::Other,
        _ => {
            if count == 1 {
                PluralCategory::One
            } else {
                PluralCategory::Other
            }
        }
    }
}

fn polish_plural_category(count: i64) -> PluralCategory {
    if count == 1 {
        return PluralCategory::One;
    }
    let abs = count.unsigned_abs();
    let mod10 = abs % 10;
    let mod100 = abs % 100;
    if (2..=4).contains(&mod10) && !(12..=14).contains(&mod100) {
        PluralCategory::Few
    } else {
        PluralCategory::Many
    }
}

fn east_slavic_plural_category(count: i64) -> PluralCategory {
    let abs = count.unsigned_abs();
    let mod10 = abs % 10;
    let mod100 = abs % 100;
    if mod10 == 1 && mod100 != 11 {
        PluralCategory::One
    } else if (2..=4).contains(&mod10) && !(12..=14).contains(&mod100) {
        PluralCategory::Few
    } else {
        PluralCategory::Many
    }
}

/// Formats a person count line with exact locale pluralization across all 12 supported locales.
pub fn mecp_quantity_line(count: i64, locale: &str) -> String {
    let stem = mecp_normalize_locale(locale);
    let cat = plural_category(count, stem);
    let template = match stem {
        "en" => match cat {
            PluralCategory::One => "{n} person",
            _ => "{n} people",
        },
        "de" => match cat {
            PluralCategory::One => "{n} Person",
            _ => "{n} Personen",
        },
        "es" => match cat {
            PluralCategory::One => "{n} persona",
            _ => "{n} personas",
        },
        "fr" => match cat {
            PluralCategory::One => "{n} personne",
            _ => "{n} personnes",
        },
        "it" => match cat {
            PluralCategory::One => "{n} persona",
            _ => "{n} persone",
        },
        "nl" => match cat {
            PluralCategory::One => "{n} persoon",
            _ => "{n} personen",
        },
        "pt" => match cat {
            PluralCategory::One => "{n} pessoa",
            _ => "{n} pessoas",
        },
        "zh-cn" => "{n} 人",
        "ko" => "{n}명",
        "pl" => match cat {
            PluralCategory::One => "{n} osoba",
            PluralCategory::Few => "{n} osoby",
            PluralCategory::Many => "{n} osób",
            PluralCategory::Other => "{n} osoby",
        },
        "ru" => match cat {
            PluralCategory::One => "{n} человек",
            PluralCategory::Few => "{n} человека",
            PluralCategory::Many => "{n} человек",
            PluralCategory::Other => "{n} человека",
        },
        "uk" => match cat {
            PluralCategory::One => "{n} людина",
            PluralCategory::Few => "{n} людини",
            PluralCategory::Many => "{n} людей",
            PluralCategory::Other => "{n} людини",
        },
        _ => match cat {
            PluralCategory::One => "{n} person",
            _ => "{n} people",
        },
    };
    template.replace("{n}", &count.to_string())
}

#[derive(Debug, Clone, Copy)]
enum DurationUnitKind {
    Day,
    Hour,
    Minute,
}

fn format_duration_part(count: i64, unit: DurationUnitKind, stem: &str) -> String {
    let cat = plural_category(count, stem);
    match stem {
        "zh-cn" => {
            let suffix = match unit {
                DurationUnitKind::Day => "天",
                DurationUnitKind::Hour => "小时",
                DurationUnitKind::Minute => "分钟",
            };
            format!("{count}{suffix}")
        }
        "ko" => {
            let suffix = match unit {
                DurationUnitKind::Day => "일",
                DurationUnitKind::Hour => "시간",
                DurationUnitKind::Minute => "분",
            };
            format!("{count}{suffix}")
        }
        _ => {
            let word = match (stem, unit, cat) {
                ("de", DurationUnitKind::Day, PluralCategory::One) => "Tag",
                ("de", DurationUnitKind::Day, _) => "Tage",
                ("de", DurationUnitKind::Hour, PluralCategory::One) => "Stunde",
                ("de", DurationUnitKind::Hour, _) => "Stunden",
                ("de", DurationUnitKind::Minute, PluralCategory::One) => "Minute",
                ("de", DurationUnitKind::Minute, _) => "Minuten",

                ("es", DurationUnitKind::Day, PluralCategory::One) => "día",
                ("es", DurationUnitKind::Day, _) => "días",
                ("es", DurationUnitKind::Hour, PluralCategory::One) => "hora",
                ("es", DurationUnitKind::Hour, _) => "horas",
                ("es", DurationUnitKind::Minute, PluralCategory::One) => "minuto",
                ("es", DurationUnitKind::Minute, _) => "minutos",

                ("fr", DurationUnitKind::Day, PluralCategory::One) => "jour",
                ("fr", DurationUnitKind::Day, _) => "jours",
                ("fr", DurationUnitKind::Hour, PluralCategory::One) => "heure",
                ("fr", DurationUnitKind::Hour, _) => "heures",
                ("fr", DurationUnitKind::Minute, PluralCategory::One) => "minute",
                ("fr", DurationUnitKind::Minute, _) => "minutes",

                ("it", DurationUnitKind::Day, PluralCategory::One) => "giorno",
                ("it", DurationUnitKind::Day, _) => "giorni",
                ("it", DurationUnitKind::Hour, PluralCategory::One) => "ora",
                ("it", DurationUnitKind::Hour, _) => "ore",
                ("it", DurationUnitKind::Minute, PluralCategory::One) => "minuto",
                ("it", DurationUnitKind::Minute, _) => "minuti",

                ("nl", DurationUnitKind::Day, PluralCategory::One) => "dag",
                ("nl", DurationUnitKind::Day, _) => "dagen",
                ("nl", DurationUnitKind::Hour, _) => "uur",
                ("nl", DurationUnitKind::Minute, PluralCategory::One) => "minuut",
                ("nl", DurationUnitKind::Minute, _) => "minuten",

                ("pt", DurationUnitKind::Day, PluralCategory::One) => "dia",
                ("pt", DurationUnitKind::Day, _) => "dias",
                ("pt", DurationUnitKind::Hour, PluralCategory::One) => "hora",
                ("pt", DurationUnitKind::Hour, _) => "horas",
                ("pt", DurationUnitKind::Minute, PluralCategory::One) => "minuto",
                ("pt", DurationUnitKind::Minute, _) => "minutos",

                ("pl", DurationUnitKind::Day, PluralCategory::One) => "dzień",
                ("pl", DurationUnitKind::Day, _) => "dni",
                ("pl", DurationUnitKind::Hour, PluralCategory::One) => "godzina",
                ("pl", DurationUnitKind::Hour, PluralCategory::Few) => "godziny",
                ("pl", DurationUnitKind::Hour, _) => "godzin",
                ("pl", DurationUnitKind::Minute, PluralCategory::One) => "minuta",
                ("pl", DurationUnitKind::Minute, PluralCategory::Few) => "minuty",
                ("pl", DurationUnitKind::Minute, _) => "minut",

                ("ru", DurationUnitKind::Day, PluralCategory::One) => "день",
                ("ru", DurationUnitKind::Day, PluralCategory::Few) => "дня",
                ("ru", DurationUnitKind::Day, _) => "дней",
                ("ru", DurationUnitKind::Hour, PluralCategory::One) => "час",
                ("ru", DurationUnitKind::Hour, PluralCategory::Few) => "часа",
                ("ru", DurationUnitKind::Hour, _) => "часов",
                ("ru", DurationUnitKind::Minute, PluralCategory::One) => "минута",
                ("ru", DurationUnitKind::Minute, PluralCategory::Few) => "минуты",
                ("ru", DurationUnitKind::Minute, _) => "минут",

                ("uk", DurationUnitKind::Day, PluralCategory::One) => "день",
                ("uk", DurationUnitKind::Day, PluralCategory::Few) => "дні",
                ("uk", DurationUnitKind::Day, _) => "днів",
                ("uk", DurationUnitKind::Hour, PluralCategory::One) => "година",
                ("uk", DurationUnitKind::Hour, PluralCategory::Few) => "години",
                ("uk", DurationUnitKind::Hour, _) => "годин",
                ("uk", DurationUnitKind::Minute, PluralCategory::One) => "хвилина",
                ("uk", DurationUnitKind::Minute, PluralCategory::Few) => "хвилини",
                ("uk", DurationUnitKind::Minute, _) => "хвилин",

                (_, DurationUnitKind::Day, PluralCategory::One) => "day",
                (_, DurationUnitKind::Day, _) => "days",
                (_, DurationUnitKind::Hour, PluralCategory::One) => "hour",
                (_, DurationUnitKind::Hour, _) => "hours",
                (_, DurationUnitKind::Minute, PluralCategory::One) => "minute",
                (_, DurationUnitKind::Minute, _) => "minutes",
            };
            format!("{count} {word}")
        }
    }
}

/// Formats an ETA duration in minutes for `R03` `[slot]` rendering across all 12 locales.
/// Falls back to a plain minute number if `minutes <= 0` or `minutes * 60` overflows `i64`.
pub fn mecp_eta_text(minutes: i64, locale: &str) -> String {
    if minutes <= 0 || minutes.checked_mul(SECONDS_PER_MINUTE).is_none() {
        return minutes.to_string();
    }
    let stem = mecp_normalize_locale(locale);
    let days = minutes / MINUTES_PER_DAY;
    let hours = (minutes % MINUTES_PER_DAY) / MINUTES_PER_HOUR;
    let mins = minutes % MINUTES_PER_HOUR;

    let mut parts = Vec::with_capacity(3);
    if days > 0 {
        parts.push(format_duration_part(days, DurationUnitKind::Day, stem));
    }
    if hours > 0 {
        parts.push(format_duration_part(hours, DurationUnitKind::Hour, stem));
    }
    if mins > 0 {
        parts.push(format_duration_part(mins, DurationUnitKind::Minute, stem));
    }
    if parts.is_empty() {
        return minutes.to_string();
    }
    let joiner = match stem {
        "zh-cn" => "",
        "ko" => " ",
        _ => ", ",
    };
    parts.join(joiner)
}

// ---------------------------------------------------------------------------
// Search helpers backed by embedded catalog
// ---------------------------------------------------------------------------

/// Builds localized searchable text for a MECP message: raw wire string + active locale
/// severity/code phrases (+ English fallback phrases when `locale` is non-English).
pub fn searchable_text_localized(input: &str, locale: &str) -> Option<String> {
    let msg = decode(input)?;
    let pack = active_pack(locale);
    let english = english_pack();
    let sev_key = severity_key(msg.severity);

    let mut seen: HashSet<&str> = HashSet::new();
    let mut parts: Vec<&str> = Vec::new();
    let mut push_unique = |s: &'static str| {
        if !s.is_empty() && seen.insert(s) {
            parts.push(s);
        }
    };

    let trimmed_input = input.trim_end_matches(['\r', '\n']);
    if let Some((local, _)) = pack.severities.get(sev_key) {
        push_unique(local.as_str());
    }
    if let Some((local, _)) = english.severities.get(sev_key) {
        push_unique(local.as_str());
    }
    for code in &msg.codes {
        if let Some(desc) = pack.codes.get(code) {
            push_unique(desc.as_str());
        }
        if let Some(desc) = english.codes.get(code) {
            push_unique(desc.as_str());
        }
    }

    let mut out = String::from(trimmed_input);
    for part in parts {
        out.push(' ');
        out.push_str(part);
    }
    Some(out)
}

/// Builds searchable text spanning all 12 embedded locales (deduplicated) for FTS indexing.
pub fn searchable_text_all_locales(input: &str) -> Option<String> {
    let msg = decode(input)?;
    let sev_key = severity_key(msg.severity);

    let mut seen: HashSet<&str> = HashSet::new();
    let mut parts: Vec<&str> = Vec::new();
    let mut push_unique = |s: &'static str| {
        if !s.is_empty() && seen.insert(s) {
            parts.push(s);
        }
    };

    for &stem in &MECP_PACK_STEMS {
        if let Some(pack) = pack_for_stem(stem) {
            if let Some((local, _)) = pack.severities.get(sev_key) {
                push_unique(local.as_str());
            }
            for code in &msg.codes {
                if let Some(desc) = pack.codes.get(code) {
                    push_unique(desc.as_str());
                }
            }
        }
    }

    let mut out = String::from(input.trim_end_matches(['\r', '\n']));
    for part in parts {
        out.push(' ');
        out.push_str(part);
    }
    Some(out)
}

/// Returns true if any search token matches a severity or code phrase in `locale` or English (case-insensitive).
pub fn mecp_contains_matching_phrase(tokens: &[String], locale: &str) -> bool {
    if tokens.is_empty() {
        return false;
    }
    let pack = active_pack(locale);
    let english = english_pack();
    let lowered_tokens: Vec<String> = tokens
        .iter()
        .map(|t| t.trim().to_lowercase())
        .filter(|t| !t.is_empty())
        .collect();
    if lowered_tokens.is_empty() {
        return false;
    }

    let matches_pack = |p: &MecpLanguagePack, token: &str| {
        p.severities
            .values()
            .any(|(local, _)| local.to_lowercase().contains(token))
            || p.codes
                .values()
                .any(|desc| desc.to_lowercase().contains(token))
    };

    lowered_tokens.iter().any(|tok| {
        matches_pack(pack, tok) || (pack.stem != english.stem && matches_pack(english, tok))
    })
}
