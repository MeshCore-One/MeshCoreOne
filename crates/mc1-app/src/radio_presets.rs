use crate::error::OpError;
use crate::node_config_planner::RadioField;

pub const RADIO_FREQUENCY_MIN_KHZ: u32 = 150_000;
pub const RADIO_FREQUENCY_MAX_KHZ: u32 = 2_500_000;
pub const RADIO_BANDWIDTH_MIN_HZ: u32 = 7_000;
pub const RADIO_BANDWIDTH_MAX_HZ: u32 = 500_000;
pub const RADIO_SPREADING_FACTOR_MIN: u8 = 5;
pub const RADIO_SPREADING_FACTOR_MAX: u8 = 12;
pub const RADIO_CODING_RATE_MIN: u8 = 5;
pub const RADIO_CODING_RATE_MAX: u8 = 8;
pub const RADIO_TX_POWER_FLOOR: i8 = -9;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum RadioRegion {
    NorthAmerica,
    SouthAmerica,
    Europe,
    Oceania,
    Asia,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PresetAvailability {
    Continent(RadioRegion),
    Countries(&'static [&'static str]),
    SubRegions {
        country: &'static str,
        areas: &'static [&'static str],
    },
    Counties {
        country: &'static str,
        state: &'static str,
        keys: &'static [&'static str],
    },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct RadioPresetSpec {
    pub id: &'static str,
    pub name: &'static str,
    pub region: RadioRegion,
    pub frequency_khz: u32,
    pub bandwidth_hz: u32,
    pub spreading_factor: u8,
    pub coding_rate: u8,
    pub repeat_section_header: Option<&'static str>,
    pub path_hash_size: Option<u8>,
    pub availability: PresetAvailability,
    pub recommendation_priority: u8,
}

impl RadioPresetSpec {
    pub const fn routing_hash_width(&self) -> Option<meshcore::RoutingHashWidth> {
        match self.path_hash_size {
            Some(size) => meshcore::RoutingHashWidth::from_byte_len(size),
            None => None,
        }
    }

    pub const fn path_hash_mode(&self) -> Option<u8> {
        match self.routing_hash_width() {
            Some(width) => Some(width.wire_mode()),
            None => None,
        }
    }
}

pub const DEFAULT_RECOMMENDATION_PRIORITY: u8 = 100;
pub const FAVORITE_RECOMMENDATION_PRIORITY: u8 = 110;

const SOCAL_COUNTIES: &[&str] = &[
    "los angeles",
    "orange",
    "san diego",
    "riverside",
    "san bernardino",
    "ventura",
    "imperial",
    "kern",
    "santa barbara",
    "san luis obispo",
];

#[allow(clippy::too_many_arguments)]
const fn preset(
    id: &'static str,
    name: &'static str,
    region: RadioRegion,
    frequency_khz: u32,
    bandwidth_hz: u32,
    spreading_factor: u8,
    coding_rate: u8,
    path_hash_size: Option<u8>,
    availability: PresetAvailability,
    recommendation_priority: u8,
) -> RadioPresetSpec {
    RadioPresetSpec {
        id,
        name,
        region,
        frequency_khz,
        bandwidth_hz,
        spreading_factor,
        coding_rate,
        repeat_section_header: None,
        path_hash_size,
        availability,
        recommendation_priority,
    }
}

#[allow(clippy::too_many_arguments)]
const fn repeat_preset(
    id: &'static str,
    name: &'static str,
    region: RadioRegion,
    frequency_khz: u32,
    bandwidth_hz: u32,
    spreading_factor: u8,
    coding_rate: u8,
    repeat_section_header: &'static str,
) -> RadioPresetSpec {
    RadioPresetSpec {
        id,
        name,
        region,
        frequency_khz,
        bandwidth_hz,
        spreading_factor,
        coding_rate,
        repeat_section_header: Some(repeat_section_header),
        path_hash_size: None,
        availability: PresetAvailability::Continent(region),
        recommendation_priority: DEFAULT_RECOMMENDATION_PRIORITY,
    }
}

use PresetAvailability::{Continent, Counties, Countries, SubRegions};
use RadioRegion::{Asia, Europe, NorthAmerica, Oceania, SouthAmerica};

const DEF: u8 = DEFAULT_RECOMMENDATION_PRIORITY;
const FAV: u8 = FAVORITE_RECOMMENDATION_PRIORITY;

pub const RADIO_PRESETS: &[RadioPresetSpec] = &[
    preset(
        "au-915",
        "Australia",
        Oceania,
        915_800,
        250_000,
        10,
        5,
        None,
        Countries(&["AU"]),
        DEF,
    ),
    preset(
        "au-narrow",
        "Australia (Narrow)",
        Oceania,
        916_575,
        62_500,
        7,
        7,
        None,
        Countries(&["AU"]),
        DEF,
    ),
    preset(
        "au-mid",
        "Australia (Mid)",
        Oceania,
        915_075,
        125_000,
        9,
        5,
        None,
        Countries(&["AU"]),
        DEF,
    ),
    preset(
        "au-sa-wa",
        "Australia: SA, WA",
        Oceania,
        923_125,
        62_500,
        8,
        8,
        None,
        SubRegions {
            country: "AU",
            areas: &["AU-SA", "AU-WA"],
        },
        DEF,
    ),
    preset(
        "au-qld",
        "Australia: QLD",
        Oceania,
        923_125,
        62_500,
        8,
        5,
        None,
        SubRegions {
            country: "AU",
            areas: &["AU-QLD"],
        },
        DEF,
    ),
    preset(
        "nz-lr",
        "New Zealand (Gisborne)",
        Oceania,
        917_375,
        250_000,
        11,
        5,
        Some(1),
        Countries(&["NZ"]),
        DEF,
    ),
    preset(
        "nz-narrow",
        "New Zealand (Narrow)",
        Oceania,
        917_375,
        62_500,
        7,
        5,
        Some(2),
        Countries(&["NZ"]),
        DEF,
    ),
    preset(
        "eu-narrow",
        "EU/UK (Narrow)",
        Europe,
        869_618,
        62_500,
        8,
        8,
        None,
        Continent(Europe),
        FAV,
    ),
    preset(
        "eu-lr",
        "EU/UK (Deprecated)",
        Europe,
        869_525,
        250_000,
        11,
        5,
        None,
        Continent(Europe),
        DEF,
    ),
    preset(
        "cz-narrow",
        "Czech Republic (Narrow)",
        Europe,
        869_432,
        62_500,
        7,
        5,
        Some(2),
        Countries(&["CZ"]),
        DEF,
    ),
    preset(
        "eu-433-lr",
        "EU 433MHz (Long Range)",
        Europe,
        433_650,
        250_000,
        11,
        5,
        None,
        Continent(Europe),
        DEF,
    ),
    preset(
        "eu-433-narrow",
        "EU 433MHz (Narrow)",
        Europe,
        433_650,
        62_500,
        8,
        8,
        None,
        Continent(Europe),
        DEF,
    ),
    preset(
        "pt-433",
        "Portugal 433",
        Europe,
        433_375,
        62_500,
        9,
        6,
        None,
        Countries(&["PT"]),
        DEF,
    ),
    preset(
        "pt-868",
        "Portugal 868",
        Europe,
        869_618,
        62_500,
        7,
        6,
        None,
        Countries(&["PT"]),
        FAV,
    ),
    preset(
        "ch",
        "Switzerland",
        Europe,
        869_618,
        62_500,
        8,
        8,
        None,
        Countries(&["CH"]),
        DEF,
    ),
    preset(
        "hu",
        "Hungary",
        Europe,
        869_618,
        62_500,
        7,
        5,
        Some(2),
        Countries(&["HU"]),
        DEF,
    ),
    preset(
        "nl",
        "Netherlands",
        Europe,
        869_618,
        62_500,
        7,
        5,
        None,
        Countries(&["NL"]),
        FAV,
    ),
    preset(
        "nl-li",
        "Netherlands (Limburg)",
        Europe,
        869_618,
        62_500,
        8,
        8,
        Some(2),
        Countries(&["NL"]),
        DEF,
    ),
    preset(
        "sk",
        "Slovakia",
        Europe,
        869_618,
        62_500,
        7,
        5,
        Some(2),
        Countries(&["SK"]),
        DEF,
    ),
    preset(
        "us-ca",
        "USA",
        NorthAmerica,
        910_525,
        62_500,
        7,
        5,
        None,
        Countries(&["US"]),
        FAV,
    ),
    preset(
        "ca",
        "Canada",
        NorthAmerica,
        910_525,
        62_500,
        7,
        5,
        Some(3),
        Countries(&["CA"]),
        FAV,
    ),
    preset(
        "ca-bc",
        "Canada: BC",
        NorthAmerica,
        909_000,
        62_500,
        7,
        5,
        None,
        SubRegions {
            country: "CA",
            areas: &["CA-BC"],
        },
        DEF,
    ),
    preset(
        "cr",
        "Costa Rica",
        NorthAmerica,
        910_525,
        125_000,
        11,
        5,
        None,
        Countries(&["CR"]),
        DEF,
    ),
    preset(
        "wcmesh",
        "WCMesh (SoCal)",
        NorthAmerica,
        927_875,
        62_500,
        7,
        5,
        Some(3),
        Counties {
            country: "US",
            state: "US-CA",
            keys: SOCAL_COUNTIES,
        },
        DEF,
    ),
    preset(
        "phillymesh",
        "PhillyMesh",
        NorthAmerica,
        919_500,
        500_000,
        10,
        5,
        Some(2),
        SubRegions {
            country: "US",
            areas: &["US-PA", "US-NJ", "US-DE", "US-MD"],
        },
        DEF,
    ),
    preset(
        "lvmesh",
        "LVMesh",
        NorthAmerica,
        910_525,
        500_000,
        10,
        5,
        Some(2),
        SubRegions {
            country: "US",
            areas: &["US-PA", "US-NJ"],
        },
        DEF,
    ),
    preset(
        "cl",
        "Chile",
        SouthAmerica,
        927_875,
        62_500,
        8,
        5,
        None,
        Countries(&["CL"]),
        DEF,
    ),
    preset(
        "br",
        "Brazil",
        SouthAmerica,
        923_125,
        62_500,
        8,
        8,
        None,
        Countries(&["BR"]),
        DEF,
    ),
    preset(
        "vn-narrow",
        "Vietnam (Narrow)",
        Asia,
        920_250,
        62_500,
        8,
        5,
        None,
        Countries(&["VN"]),
        FAV,
    ),
    preset(
        "vn",
        "Vietnam (Deprecated)",
        Asia,
        920_250,
        250_000,
        11,
        5,
        None,
        Countries(&["VN"]),
        DEF,
    ),
];

pub const REPEAT_RADIO_PRESETS: &[RadioPresetSpec] = &[
    repeat_preset(
        "repeat-433",
        "433 MHz",
        Europe,
        433_000,
        62_500,
        9,
        8,
        "EU/Asia",
    ),
    repeat_preset("repeat-869", "869 MHz", Europe, 869_495, 62_500, 8, 8, "EU"),
    repeat_preset(
        "repeat-918",
        "918 MHz",
        NorthAmerica,
        918_000,
        62_500,
        7,
        8,
        "US/AU/NZ",
    ),
];

pub const COUNTRY_CONTINENTS: &[(&str, RadioRegion)] = &[
    ("US", NorthAmerica),
    ("CA", NorthAmerica),
    ("CR", NorthAmerica),
    ("CL", SouthAmerica),
    ("BR", SouthAmerica),
    ("GB", Europe),
    ("IE", Europe),
    ("DE", Europe),
    ("FR", Europe),
    ("IT", Europe),
    ("ES", Europe),
    ("PT", Europe),
    ("NL", Europe),
    ("BE", Europe),
    ("CH", Europe),
    ("AT", Europe),
    ("CZ", Europe),
    ("PL", Europe),
    ("DK", Europe),
    ("SE", Europe),
    ("NO", Europe),
    ("FI", Europe),
    ("GR", Europe),
    ("HU", Europe),
    ("SK", Europe),
    ("RO", Europe),
    ("AU", Oceania),
    ("NZ", Oceania),
    ("VN", Asia),
    ("TH", Asia),
    ("MY", Asia),
    ("SG", Asia),
    ("PH", Asia),
    ("ID", Asia),
    ("JP", Asia),
    ("KR", Asia),
];

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SubdivisionSpec {
    pub id: &'static str,
    pub code: &'static str,
    pub english_name: &'static str,
    pub extra_names: &'static [&'static str],
}

const fn subdivision(
    id: &'static str,
    code: &'static str,
    english_name: &'static str,
    extra_names: &'static [&'static str],
) -> SubdivisionSpec {
    SubdivisionSpec {
        id,
        code,
        english_name,
        extra_names,
    }
}

pub const US_SUBDIVISIONS: &[SubdivisionSpec] = &[
    subdivision("US-AL", "AL", "Alabama", &[]),
    subdivision("US-AK", "AK", "Alaska", &[]),
    subdivision("US-AZ", "AZ", "Arizona", &[]),
    subdivision("US-AR", "AR", "Arkansas", &[]),
    subdivision("US-CA", "CA", "California", &[]),
    subdivision("US-CO", "CO", "Colorado", &[]),
    subdivision("US-CT", "CT", "Connecticut", &[]),
    subdivision("US-DE", "DE", "Delaware", &[]),
    subdivision(
        "US-DC",
        "DC",
        "District of Columbia",
        &["washington dc", "washington d.c."],
    ),
    subdivision("US-FL", "FL", "Florida", &[]),
    subdivision("US-GA", "GA", "Georgia", &[]),
    subdivision("US-HI", "HI", "Hawaii", &[]),
    subdivision("US-ID", "ID", "Idaho", &[]),
    subdivision("US-IL", "IL", "Illinois", &[]),
    subdivision("US-IN", "IN", "Indiana", &[]),
    subdivision("US-IA", "IA", "Iowa", &[]),
    subdivision("US-KS", "KS", "Kansas", &[]),
    subdivision("US-KY", "KY", "Kentucky", &[]),
    subdivision("US-LA", "LA", "Louisiana", &[]),
    subdivision("US-ME", "ME", "Maine", &[]),
    subdivision("US-MD", "MD", "Maryland", &[]),
    subdivision("US-MA", "MA", "Massachusetts", &[]),
    subdivision("US-MI", "MI", "Michigan", &[]),
    subdivision("US-MN", "MN", "Minnesota", &[]),
    subdivision("US-MS", "MS", "Mississippi", &[]),
    subdivision("US-MO", "MO", "Missouri", &[]),
    subdivision("US-MT", "MT", "Montana", &[]),
    subdivision("US-NE", "NE", "Nebraska", &[]),
    subdivision("US-NV", "NV", "Nevada", &[]),
    subdivision("US-NH", "NH", "New Hampshire", &[]),
    subdivision("US-NJ", "NJ", "New Jersey", &[]),
    subdivision("US-NM", "NM", "New Mexico", &[]),
    subdivision("US-NY", "NY", "New York", &[]),
    subdivision("US-NC", "NC", "North Carolina", &[]),
    subdivision("US-ND", "ND", "North Dakota", &[]),
    subdivision("US-OH", "OH", "Ohio", &[]),
    subdivision("US-OK", "OK", "Oklahoma", &[]),
    subdivision("US-OR", "OR", "Oregon", &[]),
    subdivision("US-PA", "PA", "Pennsylvania", &[]),
    subdivision("US-RI", "RI", "Rhode Island", &[]),
    subdivision("US-SC", "SC", "South Carolina", &[]),
    subdivision("US-SD", "SD", "South Dakota", &[]),
    subdivision("US-TN", "TN", "Tennessee", &[]),
    subdivision("US-TX", "TX", "Texas", &[]),
    subdivision("US-UT", "UT", "Utah", &[]),
    subdivision("US-VT", "VT", "Vermont", &[]),
    subdivision("US-VA", "VA", "Virginia", &[]),
    subdivision("US-WA", "WA", "Washington", &[]),
    subdivision("US-WV", "WV", "West Virginia", &[]),
    subdivision("US-WI", "WI", "Wisconsin", &[]),
    subdivision("US-WY", "WY", "Wyoming", &[]),
];

pub const AU_SUBDIVISIONS: &[SubdivisionSpec] = &[
    subdivision("AU-ACT", "ACT", "Australian Capital Territory", &[]),
    subdivision("AU-NSW", "NSW", "New South Wales", &[]),
    subdivision("AU-NT", "NT", "Northern Territory", &[]),
    subdivision("AU-QLD", "QLD", "Queensland", &[]),
    subdivision("AU-SA", "SA", "South Australia", &[]),
    subdivision("AU-TAS", "TAS", "Tasmania", &[]),
    subdivision("AU-VIC", "VIC", "Victoria", &[]),
    subdivision("AU-WA", "WA", "Western Australia", &[]),
];

pub const CA_SUBDIVISIONS: &[SubdivisionSpec] = &[
    subdivision("CA-AB", "AB", "Alberta", &[]),
    subdivision("CA-BC", "BC", "British Columbia", &[]),
    subdivision("CA-MB", "MB", "Manitoba", &[]),
    subdivision("CA-NB", "NB", "New Brunswick", &[]),
    subdivision(
        "CA-NL",
        "NL",
        "Newfoundland and Labrador",
        &["newfoundland"],
    ),
    subdivision("CA-NS", "NS", "Nova Scotia", &[]),
    subdivision("CA-NT", "NT", "Northwest Territories", &["nwt"]),
    subdivision("CA-NU", "NU", "Nunavut", &[]),
    subdivision("CA-ON", "ON", "Ontario", &[]),
    subdivision("CA-PE", "PE", "Prince Edward Island", &["pei"]),
    subdivision("CA-QC", "QC", "Quebec", &[]),
    subdivision("CA-SK", "SK", "Saskatchewan", &[]),
    subdivision("CA-YT", "YT", "Yukon", &["yukon territory"]),
];

pub const US_COUNTIES: &[(&str, &[&str])] = &[("US-CA", SOCAL_COUNTIES)];

fn subdivisions_for_country(country_code: &str) -> &'static [SubdivisionSpec] {
    if country_code.eq_ignore_ascii_case("US") {
        US_SUBDIVISIONS
    } else if country_code.eq_ignore_ascii_case("AU") {
        AU_SUBDIVISIONS
    } else if country_code.eq_ignore_ascii_case("CA") {
        CA_SUBDIVISIONS
    } else {
        &[]
    }
}

pub fn match_subdivision(country_code: &str, normalized: &str) -> Option<String> {
    subdivisions_for_country(country_code)
        .iter()
        .find(|spec| {
            spec.code.eq_ignore_ascii_case(normalized)
                || spec.english_name.eq_ignore_ascii_case(normalized)
                || spec
                    .extra_names
                    .iter()
                    .any(|alias| alias.eq_ignore_ascii_case(normalized))
        })
        .map(|spec| spec.id.to_owned())
}

pub fn match_county(country_code: &str, state_code: &str, normalized: &str) -> Option<String> {
    if !country_code.eq_ignore_ascii_case("US") {
        return None;
    }
    US_COUNTIES
        .iter()
        .find(|(state, _)| state.eq_ignore_ascii_case(state_code))
        .and_then(|(_, counties)| {
            counties
                .iter()
                .find(|county| county.eq_ignore_ascii_case(normalized))
                .map(|county| (*county).to_owned())
        })
}

pub const STANDARD_BANDWIDTHS_HZ: &[u32] = &[
    7_800, 10_400, 15_600, 20_800, 31_250, 41_700, 62_500, 125_000, 250_000, 500_000,
];

const RADIO_FREQUENCY_MATCH_TOLERANCE_KHZ: u32 = 100;
const RADIO_BANDWIDTH_MATCH_TOLERANCE_HZ: u32 = 1_000;

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct RadioRegionFilter {
    pub country_code: String,
    pub administrative_area_code: Option<String>,
    pub county_key: Option<String>,
}

fn matches_rf(
    preset: &RadioPresetSpec,
    frequency_khz: u32,
    bandwidth_hz: u32,
    spreading_factor: u8,
    coding_rate: u8,
) -> bool {
    preset.frequency_khz.abs_diff(frequency_khz) < RADIO_FREQUENCY_MATCH_TOLERANCE_KHZ
        && preset.bandwidth_hz.abs_diff(bandwidth_hz) < RADIO_BANDWIDTH_MATCH_TOLERANCE_HZ
        && preset.spreading_factor == spreading_factor
        && preset.coding_rate == coding_rate
}

pub fn matching_radio_preset_ids(
    frequency_khz: u32,
    bandwidth_hz: u32,
    spreading_factor: u8,
    coding_rate: u8,
) -> Vec<String> {
    RADIO_PRESETS
        .iter()
        .filter(|preset| {
            matches_rf(
                preset,
                frequency_khz,
                bandwidth_hz,
                spreading_factor,
                coding_rate,
            )
        })
        .map(|preset| preset.id.to_owned())
        .collect()
}

fn continent_for_country(country_code: &str) -> Option<RadioRegion> {
    COUNTRY_CONTINENTS
        .iter()
        .find(|(code, _)| code.eq_ignore_ascii_case(country_code))
        .map(|(_, region)| *region)
}

fn recommendation_order() -> Vec<&'static RadioPresetSpec> {
    let mut ordered: Vec<&RadioPresetSpec> = RADIO_PRESETS.iter().collect();
    ordered.sort_by(|lhs, rhs| {
        rhs.recommendation_priority
            .cmp(&lhs.recommendation_priority)
            .then_with(|| lhs.id.cmp(rhs.id))
    });
    ordered
}

pub fn recommended_radio_preset_id(region: &RadioRegionFilter) -> Option<String> {
    let ordered = recommendation_order();
    if let (Some(admin), Some(county)) = (
        region.administrative_area_code.as_deref(),
        region.county_key.as_deref(),
    ) && let Some(preset) = ordered.iter().find(|p| {
        matches!(
            p.availability,
            PresetAvailability::Counties {
                country,
                state,
                keys
            } if country.eq_ignore_ascii_case(&region.country_code)
                && state.eq_ignore_ascii_case(admin)
                && keys.iter().any(|k| k.eq_ignore_ascii_case(county))
        )
    }) {
        return Some(preset.id.to_owned());
    }
    if let Some(admin) = region.administrative_area_code.as_deref()
        && let Some(preset) = ordered.iter().find(|p| {
            matches!(
                p.availability,
                PresetAvailability::SubRegions { country, areas }
                    if country.eq_ignore_ascii_case(&region.country_code)
                        && areas.iter().any(|a| a.eq_ignore_ascii_case(admin))
            )
        })
    {
        return Some(preset.id.to_owned());
    }
    if let Some(preset) = ordered.iter().find(|p| {
        matches!(
            p.availability,
            PresetAvailability::Countries(codes)
                if codes.iter().any(|c| c.eq_ignore_ascii_case(&region.country_code))
        )
    }) {
        return Some(preset.id.to_owned());
    }
    let continent = continent_for_country(&region.country_code)?;
    ordered
        .iter()
        .find(|p| matches!(p.availability, PresetAvailability::Continent(r) if r == continent))
        .map(|p| p.id.to_owned())
}

pub fn resolve_radio_preset_id(
    frequency_khz: u32,
    bandwidth_hz: u32,
    spreading_factor: u8,
    coding_rate: u8,
    preferred_id: Option<&str>,
    region: Option<&RadioRegionFilter>,
) -> Option<String> {
    let matches =
        matching_radio_preset_ids(frequency_khz, bandwidth_hz, spreading_factor, coding_rate);
    if let Some(preferred) = preferred_id
        && matches.iter().any(|id| id == preferred)
    {
        return Some(preferred.to_owned());
    }
    if let Some(recommended) = region.and_then(recommended_radio_preset_id)
        && matches.iter().any(|id| id == &recommended)
    {
        return Some(recommended);
    }
    if matches.len() == 1 {
        matches.into_iter().next()
    } else {
        None
    }
}

pub fn regions_for_country(country_code: Option<&str>) -> Vec<RadioRegion> {
    match country_code.and_then(continent_for_country) {
        Some(NorthAmerica) => vec![NorthAmerica, Europe, Oceania, Asia],
        Some(Oceania) => vec![Oceania, NorthAmerica, Europe, Asia],
        Some(Europe) => vec![Europe, NorthAmerica, Oceania, Asia],
        Some(Asia) => vec![Asia, Oceania, Europe, NorthAmerica],
        Some(SouthAmerica) => vec![SouthAmerica, NorthAmerica, Europe, Oceania, Asia],
        None => vec![NorthAmerica, SouthAmerica, Europe, Oceania, Asia],
    }
}

pub fn radio_preset_ids_for_locale(country_code: Option<&str>) -> Vec<String> {
    let preferred = regions_for_country(country_code);
    let mut ordered: Vec<&RadioPresetSpec> = RADIO_PRESETS.iter().collect();
    ordered.sort_by(|lhs, rhs| {
        let lhs_rank = preferred
            .iter()
            .position(|r| *r == lhs.region)
            .unwrap_or(preferred.len());
        let rhs_rank = preferred
            .iter()
            .position(|r| *r == rhs.region)
            .unwrap_or(preferred.len());
        lhs_rank.cmp(&rhs_rank).then_with(|| lhs.name.cmp(rhs.name))
    });
    ordered.into_iter().map(|p| p.id.to_owned()).collect()
}

fn spec_is_selectable(spec: &RadioPresetSpec, region: Option<&RadioRegionFilter>) -> bool {
    match spec.availability {
        PresetAvailability::Counties {
            country,
            state,
            keys,
        } => region.is_some_and(|r| {
            r.country_code.eq_ignore_ascii_case(country)
                && r.administrative_area_code
                    .as_deref()
                    .is_some_and(|a| a.eq_ignore_ascii_case(state))
                && r.county_key
                    .as_deref()
                    .is_some_and(|key| keys.iter().any(|k| k.eq_ignore_ascii_case(key)))
        }),
        PresetAvailability::SubRegions { country, areas } => region.is_some_and(|r| {
            r.country_code.eq_ignore_ascii_case(country)
                && r.administrative_area_code
                    .as_deref()
                    .is_some_and(|area| areas.iter().any(|a| a.eq_ignore_ascii_case(area)))
        }),
        PresetAvailability::Countries(_) | PresetAvailability::Continent(_) => true,
    }
}

pub fn is_radio_preset_selectable(preset_id: &str, region: Option<&RadioRegionFilter>) -> bool {
    RADIO_PRESETS
        .iter()
        .find(|p| p.id == preset_id)
        .is_some_and(|spec| spec_is_selectable(spec, region))
}

pub fn radio_preset_ids_for_region(region: &RadioRegionFilter) -> Vec<String> {
    let country_and_below: Vec<String> = RADIO_PRESETS
        .iter()
        .filter(|spec| match spec.availability {
            PresetAvailability::Counties { country, .. }
            | PresetAvailability::SubRegions { country, .. } => {
                country.eq_ignore_ascii_case(&region.country_code)
            }
            PresetAvailability::Countries(codes) => codes
                .iter()
                .any(|c| c.eq_ignore_ascii_case(&region.country_code)),
            PresetAvailability::Continent(_) => false,
        })
        .map(|p| p.id.to_owned())
        .collect();
    if !country_and_below.is_empty() {
        return country_and_below;
    }
    let Some(continent) = continent_for_country(&region.country_code) else {
        return Vec::new();
    };
    RADIO_PRESETS
        .iter()
        .filter(
            |spec| matches!(spec.availability, PresetAvailability::Continent(r) if r == continent),
        )
        .map(|p| p.id.to_owned())
        .collect()
}

pub fn visible_radio_preset_ids(
    region: Option<&RadioRegionFilter>,
    active_preset_id: Option<&str>,
) -> Vec<String> {
    let start = match region {
        Some(r) => {
            let regional = radio_preset_ids_for_region(r);
            if regional.is_empty() {
                radio_preset_ids_for_locale(None)
            } else {
                regional
            }
        }
        None => radio_preset_ids_for_locale(None),
    };
    let mut result: Vec<String> = start
        .into_iter()
        .filter(|id| {
            active_preset_id == Some(id.as_str()) || is_radio_preset_selectable(id, region)
        })
        .collect();
    if let Some(active) = active_preset_id
        && !result.iter().any(|id| id == active)
        && RADIO_PRESETS.iter().any(|p| p.id == active)
    {
        result.push(active.to_owned());
    }
    result
}

pub fn is_valid_repeat_frequency(frequency_khz: u32) -> bool {
    REPEAT_RADIO_PRESETS
        .iter()
        .any(|preset| preset.frequency_khz == frequency_khz)
}

pub fn is_valid_repeat_frequency_with_ranges(
    frequency_khz: u32,
    allowed_ranges: Option<&[(u32, u32)]>,
) -> bool {
    match allowed_ranges {
        Some(ranges) => ranges
            .iter()
            .any(|&(lower, upper)| frequency_khz >= lower && frequency_khz <= upper),
        None => is_valid_repeat_frequency(frequency_khz),
    }
}

pub fn nearest_repeat_preset_id(frequency_khz: u32) -> Option<String> {
    REPEAT_RADIO_PRESETS
        .iter()
        .min_by_key(|p| p.frequency_khz.abs_diff(frequency_khz))
        .map(|p| p.id.to_owned())
}

pub fn reconcile_catalog_preset_id(
    current_id: Option<&str>,
    client_repeat: bool,
    frequency_khz: u32,
    bandwidth_hz: u32,
    spreading_factor: u8,
    coding_rate: u8,
) -> Option<String> {
    let current = current_id?;
    let catalog = if client_repeat {
        REPEAT_RADIO_PRESETS
    } else {
        RADIO_PRESETS
    };
    catalog
        .iter()
        .any(|preset| {
            preset.id == current
                && matches_rf(
                    preset,
                    frequency_khz,
                    bandwidth_hz,
                    spreading_factor,
                    coding_rate,
                )
        })
        .then(|| current.to_owned())
}

pub fn reconcile_catalog_preset_id_with_path_hash_mode(
    current_id: Option<&str>,
    client_repeat: bool,
    frequency_khz: u32,
    bandwidth_hz: u32,
    spreading_factor: u8,
    coding_rate: u8,
    path_hash_mode: u8,
) -> Option<String> {
    let current = current_id?;
    let catalog = if client_repeat {
        REPEAT_RADIO_PRESETS
    } else {
        RADIO_PRESETS
    };
    catalog
        .iter()
        .any(|preset| {
            preset.id == current
                && matches_rf(
                    preset,
                    frequency_khz,
                    bandwidth_hz,
                    spreading_factor,
                    coding_rate,
                )
                && preset
                    .path_hash_mode()
                    .is_none_or(|required| required == path_hash_mode)
        })
        .then(|| current.to_owned())
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct RadioPresetEntry {
    pub id: String,
    pub name: String,
    pub region: RadioRegion,
    pub frequency_khz: u32,
    pub bandwidth_hz: u32,
    pub spreading_factor: u8,
    pub coding_rate: u8,
    pub repeat_section_header: Option<String>,
    pub path_hash_size: Option<u8>,
    pub recommendation_priority: u8,
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct CountrySubdivisionEntry {
    pub id: String,
    pub english_name: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct CountryCatalogEntry {
    pub id: String,
    pub region: RadioRegion,
    pub subdivisions: Vec<CountrySubdivisionEntry>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct RadioParamLimits {
    pub frequency_min_khz: u32,
    pub frequency_max_khz: u32,
    pub bandwidth_min_hz: u32,
    pub bandwidth_max_hz: u32,
    pub standard_bandwidths_hz: Vec<u32>,
    pub spreading_factor_min: u8,
    pub spreading_factor_max: u8,
    pub coding_rate_min: u8,
    pub coding_rate_max: u8,
    pub tx_power_floor: i8,
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct RadioPresetCatalog {
    pub presets: Vec<RadioPresetEntry>,
    pub repeat_presets: Vec<RadioPresetEntry>,
    pub countries: Vec<CountryCatalogEntry>,
    pub limits: RadioParamLimits,
}

fn preset_entry(spec: &RadioPresetSpec) -> RadioPresetEntry {
    RadioPresetEntry {
        id: spec.id.to_owned(),
        name: spec.name.to_owned(),
        region: spec.region,
        frequency_khz: spec.frequency_khz,
        bandwidth_hz: spec.bandwidth_hz,
        spreading_factor: spec.spreading_factor,
        coding_rate: spec.coding_rate,
        repeat_section_header: spec.repeat_section_header.map(str::to_owned),
        path_hash_size: spec.path_hash_size,
        recommendation_priority: spec.recommendation_priority,
    }
}

pub fn radio_preset_catalog() -> RadioPresetCatalog {
    RadioPresetCatalog {
        presets: RADIO_PRESETS.iter().map(preset_entry).collect(),
        repeat_presets: REPEAT_RADIO_PRESETS.iter().map(preset_entry).collect(),
        countries: COUNTRY_CONTINENTS
            .iter()
            .map(|(code, region)| CountryCatalogEntry {
                id: (*code).to_owned(),
                region: *region,
                subdivisions: subdivisions_for_country(code)
                    .iter()
                    .map(|spec| CountrySubdivisionEntry {
                        id: spec.id.to_owned(),
                        english_name: spec.english_name.to_owned(),
                    })
                    .collect(),
            })
            .collect(),
        limits: RadioParamLimits {
            frequency_min_khz: RADIO_FREQUENCY_MIN_KHZ,
            frequency_max_khz: RADIO_FREQUENCY_MAX_KHZ,
            bandwidth_min_hz: RADIO_BANDWIDTH_MIN_HZ,
            bandwidth_max_hz: RADIO_BANDWIDTH_MAX_HZ,
            standard_bandwidths_hz: STANDARD_BANDWIDTHS_HZ.to_vec(),
            spreading_factor_min: RADIO_SPREADING_FACTOR_MIN,
            spreading_factor_max: RADIO_SPREADING_FACTOR_MAX,
            coding_rate_min: RADIO_CODING_RATE_MIN,
            coding_rate_max: RADIO_CODING_RATE_MAX,
            tx_power_floor: RADIO_TX_POWER_FLOOR,
        },
    }
}

pub fn validate_radio_params(
    frequency_khz: u32,
    bandwidth_hz: u32,
    spreading_factor: u8,
    coding_rate: u8,
    tx_power: Option<i8>,
    max_tx_power: i8,
) -> Result<(), OpError> {
    if !(RADIO_FREQUENCY_MIN_KHZ..=RADIO_FREQUENCY_MAX_KHZ).contains(&frequency_khz) {
        return Err(OpError::InvalidRadioSettings {
            field: RadioField::Frequency,
        });
    }
    if !(RADIO_BANDWIDTH_MIN_HZ..=RADIO_BANDWIDTH_MAX_HZ).contains(&bandwidth_hz) {
        return Err(OpError::InvalidRadioSettings {
            field: RadioField::Bandwidth,
        });
    }
    if !(RADIO_SPREADING_FACTOR_MIN..=RADIO_SPREADING_FACTOR_MAX).contains(&spreading_factor) {
        return Err(OpError::InvalidRadioSettings {
            field: RadioField::SpreadingFactor,
        });
    }
    if !(RADIO_CODING_RATE_MIN..=RADIO_CODING_RATE_MAX).contains(&coding_rate) {
        return Err(OpError::InvalidRadioSettings {
            field: RadioField::CodingRate,
        });
    }
    if let Some(power) = tx_power
        && (power < RADIO_TX_POWER_FLOOR || power > max_tx_power)
    {
        return Err(OpError::InvalidRadioSettings {
            field: RadioField::TxPower,
        });
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reconcile_catalog_preset_id_checks_rf_for_repeat_presets() {
        assert_eq!(
            reconcile_catalog_preset_id(Some("repeat-918"), true, 918_000, 62_500, 7, 8),
            Some("repeat-918".to_owned())
        );
        assert_eq!(
            reconcile_catalog_preset_id(Some("repeat-918"), true, 918_000, 62_500, 11, 8),
            None
        );
        assert_eq!(
            reconcile_catalog_preset_id(Some("repeat-918"), true, 910_525, 62_500, 7, 8),
            None
        );
        assert_eq!(
            reconcile_catalog_preset_id(Some("us-ca"), true, 910_525, 62_500, 7, 5),
            None
        );
        assert_eq!(
            reconcile_catalog_preset_id(Some("repeat-918"), false, 918_000, 62_500, 7, 8),
            None
        );
    }

    #[test]
    fn regions_for_country_matches_all_country_continents() {
        for &(code, continent) in COUNTRY_CONTINENTS {
            let regions = regions_for_country(Some(code));
            assert_eq!(
                regions.first().copied(),
                Some(continent),
                "country {code} should prioritize {continent:?}, got {regions:?}"
            );
        }
        for code in ["PL", "DK", "SE", "NO", "FI", "GR", "RO"] {
            assert_eq!(regions_for_country(Some(code))[0], RadioRegion::Europe);
        }
        for code in ["JP", "KR"] {
            assert_eq!(regions_for_country(Some(code))[0], RadioRegion::Asia);
        }
    }

    #[test]
    fn country_catalog_matches_continents_and_subdivision_counts() {
        use std::collections::{BTreeMap, BTreeSet};

        let catalog = radio_preset_catalog();
        assert_eq!(catalog.countries.len(), 36);
        let continent_entries: BTreeMap<&str, RadioRegion> =
            COUNTRY_CONTINENTS.iter().copied().collect();
        let country_entries: BTreeMap<&str, RadioRegion> = catalog
            .countries
            .iter()
            .map(|c| (c.id.as_str(), c.region))
            .collect();
        assert_eq!(continent_entries, country_entries);

        let subs_for = |code: &str| -> BTreeSet<&str> {
            catalog
                .countries
                .iter()
                .find(|c| c.id == code)
                .expect("country present")
                .subdivisions
                .iter()
                .map(|s| s.id.as_str())
                .collect()
        };

        let us_ids = subs_for("US");
        assert_eq!(us_ids.len(), 51);
        for id in ["US-CA", "US-TX", "US-DC", "US-HI"] {
            assert!(us_ids.contains(id), "missing {id}");
        }

        let au_ids = subs_for("AU");
        assert_eq!(
            au_ids,
            BTreeSet::from([
                "AU-ACT", "AU-NSW", "AU-NT", "AU-QLD", "AU-SA", "AU-TAS", "AU-VIC", "AU-WA",
            ])
        );

        let ca_ids = subs_for("CA");
        assert_eq!(
            ca_ids,
            BTreeSet::from([
                "CA-AB", "CA-BC", "CA-MB", "CA-NB", "CA-NL", "CA-NS", "CA-NT", "CA-NU", "CA-ON",
                "CA-PE", "CA-QC", "CA-SK", "CA-YT",
            ])
        );

        for country in &catalog.countries {
            if !matches!(country.id.as_str(), "US" | "AU" | "CA") {
                assert!(
                    country.subdivisions.is_empty(),
                    "unexpected subdivisions for {}",
                    country.id
                );
            }
        }

        for (country, specs) in [
            ("US", US_SUBDIVISIONS),
            ("AU", AU_SUBDIVISIONS),
            ("CA", CA_SUBDIVISIONS),
        ] {
            for spec in specs {
                assert_eq!(spec.id, format!("{country}-{}", spec.code));
            }
        }
    }

    #[test]
    fn match_subdivision_resolves_codes_names_and_aliases() {
        let cases = [
            ("US", "ca", Some("US-CA")),
            ("US", "california", Some("US-CA")),
            ("US", "California", Some("US-CA")),
            ("US", "pennsylvania", Some("US-PA")),
            ("US", "pa", Some("US-PA")),
            ("US", "new jersey", Some("US-NJ")),
            ("US", "delaware", Some("US-DE")),
            ("US", "maryland", Some("US-MD")),
            ("US", "texas", Some("US-TX")),
            ("US", "tx", Some("US-TX")),
            ("US", "district of columbia", Some("US-DC")),
            ("US", "dc", Some("US-DC")),
            ("US", "washington dc", Some("US-DC")),
            ("US", "washington d.c.", Some("US-DC")),
            ("AU", "qld", Some("AU-QLD")),
            ("AU", "queensland", Some("AU-QLD")),
            ("AU", "south australia", Some("AU-SA")),
            ("AU", "wa", Some("AU-WA")),
            ("AU", "victoria", Some("AU-VIC")),
            ("AU", "nsw", Some("AU-NSW")),
            ("CA", "pei", Some("CA-PE")),
            ("CA", "nwt", Some("CA-NT")),
            ("CA", "newfoundland", Some("CA-NL")),
            ("CA", "yukon territory", Some("CA-YT")),
            ("CA", "british columbia", Some("CA-BC")),
            ("CA", "bc", Some("CA-BC")),
            ("CA", "quebec", Some("CA-QC")),
            ("CA", "qc", Some("CA-QC")),
            ("US", "zz", None),
            ("US", "pr", None),
            ("US", "", None),
            ("DE", "bavaria", None),
            ("XX", "california", None),
            ("CA", "california", None),
            ("AU", "tx", None),
        ];
        for (country, normalized, expected) in cases {
            assert_eq!(
                match_subdivision(country, normalized).as_deref(),
                expected,
                "country={country} normalized={normalized:?}"
            );
        }
    }

    #[test]
    fn match_county_resolves_socal_and_rejects_misses() {
        assert_eq!(SOCAL_COUNTIES.len(), 10);
        for county in SOCAL_COUNTIES {
            assert_eq!(
                match_county("US", "US-CA", county).as_deref(),
                Some(*county)
            );
        }
        assert_eq!(
            match_county("US", "US-CA", "los angeles").as_deref(),
            Some("los angeles")
        );
        assert_eq!(
            match_county("US", "US-CA", "san luis obispo").as_deref(),
            Some("san luis obispo")
        );

        let misses = [
            ("US", "US-CA", "sacramento"),
            ("US", "US-PA", "philadelphia"),
            ("US", "US-TX", "los angeles"),
            ("AU", "AU-QLD", "los angeles"),
            ("CA", "CA-ON", "york"),
            ("US", "", "los angeles"),
        ];
        for (country, state, normalized) in misses {
            assert_eq!(
                match_county(country, state, normalized),
                None,
                "country={country} state={state} normalized={normalized:?}"
            );
        }
    }

    #[test]
    fn subdivision_and_county_matching_folds_ascii_case_uniformly() {
        assert_eq!(
            match_subdivision("us", "Washington DC").as_deref(),
            Some("US-DC")
        );
        assert_eq!(
            match_subdivision("US", "WASHINGTON D.C.").as_deref(),
            Some("US-DC")
        );
        assert_eq!(match_subdivision("ca", "PEI").as_deref(), Some("CA-PE"));
        assert_eq!(
            match_subdivision("Ca", "Yukon Territory").as_deref(),
            Some("CA-YT")
        );
        assert_eq!(
            match_county("us", "us-ca", "Los Angeles").as_deref(),
            Some("los angeles")
        );
        assert_eq!(
            match_county("US", "US-CA", "SAN LUIS OBISPO").as_deref(),
            Some("san luis obispo")
        );
    }

    #[test]
    fn repeat_frequency_check_uses_dynamic_ranges_and_falls_back_to_presets() {
        assert!(is_valid_repeat_frequency_with_ranges(918_000, None));
        assert!(!is_valid_repeat_frequency_with_ranges(869_525, None));
        let custom = [(869_500, 869_550)];
        assert!(is_valid_repeat_frequency_with_ranges(
            869_525,
            Some(&custom)
        ));
        assert!(!is_valid_repeat_frequency_with_ranges(
            918_000,
            Some(&custom)
        ));
    }
}
