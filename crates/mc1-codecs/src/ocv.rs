//! Battery Open Circuit Voltage (OCV) presets, curve interpolation, validation, and low-battery alert policy.

use std::collections::{HashMap, HashSet};

pub const OCV_POINT_COUNT: usize = 11;
pub const OCV_MIN_VALID_MILLIVOLTS: u32 = 1_000;
pub const OCV_MAX_VALID_MILLIVOLTS: u32 = 99_999;

pub const LOW_BATTERY_CRITICAL_FLOOR: u8 = 5;
pub const LOW_BATTERY_MAX_THRESHOLD: u8 = 30;
pub const LOW_BATTERY_THRESHOLD_STEP: u8 = 5;
pub const LOW_BATTERY_DEFAULT_THRESHOLD: u8 = 20;
pub const LOW_BATTERY_REARM_HYSTERESIS: u8 = 5;
pub const LOW_BATTERY_ALLOWED_THRESHOLDS: [u8; 6] = [5, 10, 15, 20, 25, 30];

const FULL_PERCENT: u8 = 100;
const EMPTY_PERCENT: u8 = 0;
const SEGMENT_SPAN_PERCENT: u8 = 10;
const LINEAR_MIN_VOLTS: f64 = 3.0;
const LINEAR_SPAN_VOLTS: f64 = 1.2;
const MV_PER_VOLT: f64 = 1000.0;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum OcvPresetCategory {
    BatteryChemistry,
    DeviceSpecific,
}

/// Battery OCV presets matching both Apple (`OCVPreset.swift`) and Android (`BatteryOcvGrid.kt`).
/// Raw string values are the backup `ocvPreset` wire format and must remain stable.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum OcvPreset {
    LiIon,
    LiFePo4,
    LeadAcid,
    Alkaline,
    NiMh,
    Lto,
    TrackerT1000E,
    HeltecPocket5000,
    HeltecPocket10000,
    SeeedWioTracker,
    SeeedSolarNode,
    R1Neo,
    WisMeshTag,
    LilyGoTBeam1W,
    ThinkNodeM6,
    ThinkNodeM1,
    ThinkNodeM5,
    ThinkNodeM9,
    MuziBase,
    MeshTrackerX1,
    Custom,
}

impl OcvPreset {
    pub const ALL: [Self; 21] = [
        Self::LiIon,
        Self::LiFePo4,
        Self::LeadAcid,
        Self::Alkaline,
        Self::NiMh,
        Self::Lto,
        Self::TrackerT1000E,
        Self::HeltecPocket5000,
        Self::HeltecPocket10000,
        Self::SeeedWioTracker,
        Self::SeeedSolarNode,
        Self::R1Neo,
        Self::WisMeshTag,
        Self::LilyGoTBeam1W,
        Self::ThinkNodeM6,
        Self::ThinkNodeM1,
        Self::ThinkNodeM5,
        Self::ThinkNodeM9,
        Self::MuziBase,
        Self::MeshTrackerX1,
        Self::Custom,
    ];

    pub const fn raw_value(self) -> &'static str {
        match self {
            Self::LiIon => "liIon",
            Self::LiFePo4 => "liFePO4",
            Self::LeadAcid => "leadAcid",
            Self::Alkaline => "alkaline",
            Self::NiMh => "niMH",
            Self::Lto => "lto",
            Self::TrackerT1000E => "trackerT1000E",
            Self::HeltecPocket5000 => "heltecPocket5000",
            Self::HeltecPocket10000 => "heltecPocket10000",
            Self::SeeedWioTracker => "seeedWioTracker",
            Self::SeeedSolarNode => "seeedSolarNode",
            Self::R1Neo => "r1Neo",
            Self::WisMeshTag => "wisMeshTag",
            Self::LilyGoTBeam1W => "lilyGoTBeam1W",
            Self::ThinkNodeM6 => "thinkNodeM6",
            Self::ThinkNodeM1 => "thinkNodeM1",
            Self::ThinkNodeM5 => "thinkNodeM5",
            Self::ThinkNodeM9 => "thinkNodeM9",
            Self::MuziBase => "muziBase",
            Self::MeshTrackerX1 => "meshTrackerX1",
            Self::Custom => "custom",
        }
    }

    pub fn from_raw(raw: &str) -> Option<Self> {
        Self::ALL.into_iter().find(|p| p.raw_value() == raw)
    }

    pub const fn display_name(self) -> &'static str {
        match self {
            Self::LiIon => "Li-Ion (Default)",
            Self::LiFePo4 => "LiFePO4",
            Self::LeadAcid => "Lead Acid",
            Self::Alkaline => "Alkaline",
            Self::NiMh => "NiMH",
            Self::Lto => "LTO",
            Self::TrackerT1000E => "Tracker T1000-E",
            Self::HeltecPocket5000 => "Heltec Pocket 5000",
            Self::HeltecPocket10000 => "Heltec Pocket 10000",
            Self::SeeedWioTracker => "Seeed WIO Tracker",
            Self::SeeedSolarNode => "Seeed Solar Node",
            Self::R1Neo => "R1 Neo",
            Self::WisMeshTag => "WisMesh Tag",
            Self::LilyGoTBeam1W => "LilyGo T-Beam 1W",
            Self::ThinkNodeM6 => "ThinkNode M6",
            Self::ThinkNodeM1 => "ThinkNode M1",
            Self::ThinkNodeM5 => "ThinkNode M5",
            Self::ThinkNodeM9 => "ThinkNode M9",
            Self::MuziBase => "Muzi Base",
            Self::MeshTrackerX1 => "MeshTracker X1",
            Self::Custom => "Custom",
        }
    }

    pub const fn category(self) -> OcvPresetCategory {
        match self {
            Self::LiIon
            | Self::LiFePo4
            | Self::LeadAcid
            | Self::Alkaline
            | Self::NiMh
            | Self::Lto => OcvPresetCategory::BatteryChemistry,
            _ => OcvPresetCategory::DeviceSpecific,
        }
    }

    /// The 11-point OCV curve in millivolts (100%, 90%, ..., 0%).
    pub const fn ocv_millivolts(self) -> [u32; OCV_POINT_COUNT] {
        match self {
            Self::LiIon | Self::Custom => [
                4190, 4050, 3990, 3890, 3800, 3720, 3630, 3530, 3420, 3300, 3100,
            ],
            Self::LiFePo4 => [
                3400, 3350, 3320, 3290, 3270, 3260, 3250, 3230, 3200, 3120, 3000,
            ],
            Self::LeadAcid => [
                2120, 2090, 2070, 2050, 2030, 2010, 1990, 1980, 1970, 1960, 1950,
            ],
            Self::Alkaline => [
                1580, 1400, 1350, 1300, 1280, 1250, 1230, 1190, 1150, 1100, 1000,
            ],
            Self::NiMh => [
                1400, 1300, 1280, 1270, 1260, 1250, 1240, 1230, 1210, 1150, 1000,
            ],
            Self::Lto => [
                2770, 2650, 2540, 2420, 2300, 2180, 2060, 1940, 1800, 1680, 1550,
            ],
            Self::TrackerT1000E => [
                4190, 4042, 3957, 3885, 3820, 3776, 3746, 3725, 3696, 3644, 3100,
            ],
            Self::HeltecPocket5000 => [
                4300, 4240, 4120, 4000, 3888, 3800, 3740, 3698, 3655, 3580, 3400,
            ],
            Self::HeltecPocket10000 => [
                4100, 4060, 3960, 3840, 3729, 3625, 3550, 3500, 3420, 3345, 3100,
            ],
            Self::SeeedWioTracker => [
                4200, 3876, 3826, 3763, 3713, 3660, 3573, 3485, 3422, 3359, 3300,
            ],
            Self::SeeedSolarNode => [
                4200, 3986, 3922, 3812, 3734, 3645, 3527, 3420, 3281, 3150, 2986,
            ],
            Self::R1Neo => [
                4120, 4020, 4000, 3940, 3870, 3820, 3750, 3630, 3550, 3450, 3100,
            ],
            Self::WisMeshTag => [
                4160, 4020, 3940, 3870, 3810, 3760, 3740, 3720, 3680, 3620, 2990,
            ],
            Self::LilyGoTBeam1W => [
                7950, 7850, 7750, 7580, 7440, 7310, 7150, 7005, 6860, 6685, 6000,
            ],
            Self::ThinkNodeM6 => [
                4080, 3990, 3935, 3880, 3825, 3770, 3715, 3660, 3605, 3550, 3500,
            ],
            Self::ThinkNodeM1 | Self::ThinkNodeM5 => [
                4200, 4077, 4028, 3946, 3873, 3807, 3734, 3652, 3562, 3464, 3300,
            ],
            Self::ThinkNodeM9 => [
                4200, 4080, 3980, 3920, 3870, 3820, 3790, 3750, 3700, 3600, 3100,
            ],
            Self::MuziBase => [
                4050, 4010, 3990, 3930, 3870, 3820, 3740, 3630, 3550, 3450, 3100,
            ],
            Self::MeshTrackerX1 => [
                4290, 4118, 4002, 3889, 3798, 3728, 3677, 3643, 3594, 3500, 3100,
            ],
        }
    }

    pub fn selectable_presets() -> Vec<Self> {
        Self::ALL
            .into_iter()
            .filter(|&p| p != Self::Custom)
            .collect()
    }

    pub fn battery_chemistry_presets() -> Vec<Self> {
        Self::ALL
            .into_iter()
            .filter(|p| p.category() == OcvPresetCategory::BatteryChemistry)
            .collect()
    }

    pub fn node_presets() -> Vec<Self> {
        let mut presets = Self::battery_chemistry_presets();
        presets.push(Self::SeeedSolarNode);
        presets
    }

    /// Exact case-sensitive lookup matching firmware `getManufacturerName()` strings.
    pub fn for_manufacturer(name: &str) -> Option<Self> {
        match name {
            "Seeed Tracker T1000-e" | "Seeed Tracker T1000-E" => Some(Self::TrackerT1000E),
            "Seeed Wio Tracker L1" => Some(Self::SeeedWioTracker),
            "Seeed SenseCap Solar" => Some(Self::SeeedSolarNode),
            "RAK WisMesh Tag" => Some(Self::WisMeshTag),
            "LilyGo T-Beam 1W" => Some(Self::LilyGoTBeam1W),
            "Elecrow ThinkNode M6" => Some(Self::ThinkNodeM6),
            "Elecrow ThinkNode-M1" => Some(Self::ThinkNodeM1),
            "Elecrow ThinkNode M5" => Some(Self::ThinkNodeM5),
            "Elecrow ThinkNode M9" => Some(Self::ThinkNodeM9),
            "Muzi Base Uno" | "Muzi Base Duo" => Some(Self::MuziBase),
            "Seeed SenseCAP MeshTracker X1" => Some(Self::MeshTrackerX1),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct OcvPresetInfo {
    pub preset: OcvPreset,
    pub raw_value: String,
    pub display_name: String,
    pub category: OcvPresetCategory,
    pub ocv_millivolts: Vec<u32>,
}

impl From<OcvPreset> for OcvPresetInfo {
    fn from(preset: OcvPreset) -> Self {
        Self {
            preset,
            raw_value: preset.raw_value().to_owned(),
            display_name: preset.display_name().to_owned(),
            category: preset.category(),
            ocv_millivolts: preset.ocv_millivolts().to_vec(),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum OcvCurveValidationError {
    OutOfRange { percent: u8 },
    NotDescending,
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct OcvEditorState {
    pub preset: OcvPreset,
    pub values: Vec<u32>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum BatteryTier {
    Critical,
    Low,
    Medium,
    Full,
}

pub fn all_ocv_preset_infos() -> Vec<OcvPresetInfo> {
    OcvPreset::ALL
        .into_iter()
        .map(OcvPresetInfo::from)
        .collect()
}

pub fn ocv_preset_info(preset: OcvPreset) -> OcvPresetInfo {
    OcvPresetInfo::from(preset)
}

pub fn ocv_preset_for_manufacturer(name: &str) -> Option<OcvPreset> {
    OcvPreset::for_manufacturer(name)
}

/// Linear LiPo voltage-to-percent fallback (`3.0V = 0%`, `4.2V = 100%`).
pub fn linear_battery_percent(millivolts: u32) -> u8 {
    let volts = f64::from(millivolts) / MV_PER_VOLT;
    let percent = ((volts - LINEAR_MIN_VOLTS) / LINEAR_SPAN_VOLTS) * f64::from(FULL_PERCENT);
    percent
        .round()
        .clamp(f64::from(EMPTY_PERCENT), f64::from(FULL_PERCENT)) as u8
}

/// Piecewise-linear voltage-to-percent interpolation over an 11-point OCV array (100%..0%).
/// Falls back to `linear_battery_percent` when `ocv_millivolts.len() != 11`.
pub fn ocv_voltage_to_percent(millivolts: u32, ocv_millivolts: &[u32]) -> u8 {
    if ocv_millivolts.len() != OCV_POINT_COUNT {
        return linear_battery_percent(millivolts);
    }
    if millivolts >= ocv_millivolts[0] {
        return FULL_PERCENT;
    }
    if millivolts <= ocv_millivolts[OCV_POINT_COUNT - 1] {
        return EMPTY_PERCENT;
    }
    for index in 0..(OCV_POINT_COUNT - 1) {
        let upper_v = ocv_millivolts[index];
        let lower_v = ocv_millivolts[index + 1];
        if millivolts >= lower_v {
            let base_percent = ((OCV_POINT_COUNT - 2 - index) as u8) * SEGMENT_SPAN_PERCENT;
            if upper_v <= lower_v {
                return base_percent;
            }
            let segment = f64::from(millivolts - lower_v) / f64::from(upper_v - lower_v);
            let interpolated =
                f64::from(base_percent) + (segment * f64::from(SEGMENT_SPAN_PERCENT)).round();
            return interpolated.clamp(f64::from(EMPTY_PERCENT), f64::from(FULL_PERCENT)) as u8;
        }
    }
    EMPTY_PERCENT
}

pub fn estimate_battery_percent(millivolts: u32, ocv_millivolts: &[u32]) -> u8 {
    ocv_voltage_to_percent(millivolts, ocv_millivolts)
}

pub const fn battery_tier(percent: u8) -> BatteryTier {
    if percent <= 10 {
        BatteryTier::Critical
    } else if percent <= 20 {
        BatteryTier::Low
    } else if percent <= 50 {
        BatteryTier::Medium
    } else {
        BatteryTier::Full
    }
}

/// Parses a comma-separated 11-point millivolt array.
/// Returns `None` if blank, any entry fails to parse as `u32`, or count != 11.
pub fn parse_custom_ocv_array(raw: &str) -> Option<Vec<u32>> {
    if raw.trim().is_empty() {
        return None;
    }
    let parsed: Vec<u32> = raw
        .split(',')
        .filter_map(|part| part.trim().parse::<u32>().ok())
        .collect();
    (parsed.len() == OCV_POINT_COUNT).then_some(parsed)
}

pub fn encode_custom_ocv_array(values: &[u32]) -> String {
    values
        .iter()
        .map(u32::to_string)
        .collect::<Vec<_>>()
        .join(",")
}

/// Validates an OCV curve: checks valid millivolt range `1000..=99999` first,
/// then requires exactly 11 strictly descending points.
pub fn validate_ocv_curve(values: &[u32]) -> Option<OcvCurveValidationError> {
    for (index, &value) in values.iter().enumerate() {
        if !(OCV_MIN_VALID_MILLIVOLTS..=OCV_MAX_VALID_MILLIVOLTS).contains(&value) {
            let percent = OCV_POINT_COUNT
                .saturating_sub(1)
                .saturating_sub(index)
                .saturating_mul(usize::from(SEGMENT_SPAN_PERCENT)) as u8;
            return Some(OcvCurveValidationError::OutOfRange { percent });
        }
    }
    if values.len() != OCV_POINT_COUNT || values.windows(2).any(|w| w[0] <= w[1]) {
        return Some(OcvCurveValidationError::NotDescending);
    }
    None
}

pub fn ocv_field_has_error(index: u32, values: &[u32]) -> bool {
    let idx = index as usize;
    let Some(&value) = values.get(idx) else {
        return true;
    };
    let out_of_range = !(OCV_MIN_VALID_MILLIVOLTS..=OCV_MAX_VALID_MILLIVOLTS).contains(&value);
    let breaks_prev = idx > 0 && values[idx - 1] <= value;
    let breaks_next = idx + 1 < values.len() && value <= values[idx + 1];
    out_of_range || breaks_prev || breaks_next
}

pub const fn ocv_percent_at_index(index: u32) -> Option<u8> {
    if (index as usize) >= OCV_POINT_COUNT {
        return None;
    }
    Some(((OCV_POINT_COUNT - 1 - index as usize) as u8) * SEGMENT_SPAN_PERCENT)
}

pub fn active_ocv_array(preset_raw: Option<&str>, custom_array: Option<&str>) -> Vec<u32> {
    let custom = custom_array.and_then(parse_custom_ocv_array);
    if preset_raw == Some(OcvPreset::Custom.raw_value())
        && let Some(values) = custom
    {
        return values;
    }
    let preset = preset_raw
        .and_then(OcvPreset::from_raw)
        .unwrap_or(OcvPreset::LiIon);
    if preset == OcvPreset::Custom {
        OcvPreset::LiIon.ocv_millivolts().to_vec()
    } else {
        preset.ocv_millivolts().to_vec()
    }
}

pub fn load_ocv_editor_state(
    preset_raw: Option<&str>,
    custom_array: Option<&str>,
) -> OcvEditorState {
    let custom = custom_array.and_then(parse_custom_ocv_array);
    if preset_raw == Some(OcvPreset::Custom.raw_value())
        && let Some(values) = custom
    {
        return OcvEditorState {
            preset: OcvPreset::Custom,
            values,
        };
    }
    match preset_raw.and_then(OcvPreset::from_raw) {
        Some(preset) if preset != OcvPreset::Custom => OcvEditorState {
            preset,
            values: preset.ocv_millivolts().to_vec(),
        },
        _ => OcvEditorState {
            preset: OcvPreset::LiIon,
            values: OcvPreset::LiIon.ocv_millivolts().to_vec(),
        },
    }
}

// ---------------------------------------------------------------------------
// LowBatteryAlertPolicy & hysteresis tracker
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct LowBatteryAlertPolicy {
    pub threshold: u8,
}

impl LowBatteryAlertPolicy {
    pub fn new(threshold: i32) -> Self {
        Self {
            threshold: normalize_low_battery_threshold(threshold),
        }
    }

    pub fn thresholds(self) -> Vec<u8> {
        low_battery_policy_thresholds(self)
    }
}

impl Default for LowBatteryAlertPolicy {
    fn default() -> Self {
        Self {
            threshold: LOW_BATTERY_DEFAULT_THRESHOLD,
        }
    }
}

pub fn normalize_low_battery_threshold(value: i32) -> u8 {
    let clamped = value.clamp(
        i32::from(LOW_BATTERY_CRITICAL_FLOOR),
        i32::from(LOW_BATTERY_MAX_THRESHOLD),
    );
    let step = i32::from(LOW_BATTERY_THRESHOLD_STEP);
    let remainder = clamped % step;
    if remainder == 0 {
        return clamped as u8;
    }
    let rounded_down = clamped - remainder;
    let rounded = if remainder * 2 >= step {
        rounded_down + step
    } else {
        rounded_down
    };
    rounded.min(i32::from(LOW_BATTERY_MAX_THRESHOLD)) as u8
}

pub fn low_battery_policy_thresholds(policy: LowBatteryAlertPolicy) -> Vec<u8> {
    let normalized = normalize_low_battery_threshold(i32::from(policy.threshold));
    if normalized == LOW_BATTERY_CRITICAL_FLOOR {
        vec![LOW_BATTERY_CRITICAL_FLOOR]
    } else {
        vec![normalized, LOW_BATTERY_CRITICAL_FLOOR]
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct LowBatteryHysteresisEvaluation {
    /// Previously notified thresholds that remain armed (not yet recovered past threshold + hysteresis).
    pub remaining_notified: Vec<u8>,
    /// Policy thresholds crossed at `percentage` that are not currently in `remaining_notified`, highest first.
    pub newly_crossed: Vec<u8>,
}

/// Pure hysteresis evaluation step for a single radio's battery reading.
///
/// 1. Re-arms any previously notified threshold `t` once `percentage >= t + LOW_BATTERY_REARM_HYSTERESIS`.
/// 2. Returns policy thresholds where `percentage <= t` and `t` is not still armed.
pub fn evaluate_low_battery_alerts(
    percentage: u8,
    already_notified: &[u8],
    policy: LowBatteryAlertPolicy,
) -> LowBatteryHysteresisEvaluation {
    let mut remaining_notified: Vec<u8> = already_notified
        .iter()
        .copied()
        .filter(|&t| percentage < t.saturating_add(LOW_BATTERY_REARM_HYSTERESIS))
        .collect();
    remaining_notified.sort_unstable_by(|a, b| b.cmp(a));
    remaining_notified.dedup();

    let newly_crossed = low_battery_policy_thresholds(policy)
        .into_iter()
        .filter(|&t| percentage <= t && !remaining_notified.contains(&t))
        .collect();

    LowBatteryHysteresisEvaluation {
        remaining_notified,
        newly_crossed,
    }
}

/// Stateful per-radio tracker mirroring `LowBatteryAlertTracker` on Apple and Android.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct LowBatteryAlertTracker {
    notified: HashMap<String, HashSet<u8>>,
}

impl LowBatteryAlertTracker {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn rearm_recovered(&mut self, percentage: u8, radio_id: &str) {
        let Some(armed) = self.notified.get_mut(radio_id) else {
            return;
        };
        armed.retain(|&t| percentage < t.saturating_add(LOW_BATTERY_REARM_HYSTERESIS));
        if armed.is_empty() {
            self.notified.remove(radio_id);
        }
    }

    pub fn unnotified_crossed_thresholds(
        &self,
        percentage: u8,
        radio_id: &str,
        policy: LowBatteryAlertPolicy,
    ) -> Vec<u8> {
        let already = self.notified.get(radio_id);
        policy
            .thresholds()
            .into_iter()
            .filter(|&t| percentage <= t && !already.is_some_and(|set| set.contains(&t)))
            .collect()
    }

    pub fn mark_notified(&mut self, thresholds: &[u8], radio_id: &str) {
        if thresholds.is_empty() {
            return;
        }
        self.notified
            .entry(radio_id.to_owned())
            .or_default()
            .extend(thresholds.iter().copied());
    }

    pub fn unmark_notified(&mut self, thresholds: &[u8], radio_id: &str) {
        let Some(armed) = self.notified.get_mut(radio_id) else {
            return;
        };
        for t in thresholds {
            armed.remove(t);
        }
        if armed.is_empty() {
            self.notified.remove(radio_id);
        }
    }
}
