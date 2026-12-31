use crate::radio_cli::RadioCliKey;
use crate::radio_presets::{
    RADIO_BANDWIDTH_MAX_HZ, RADIO_BANDWIDTH_MIN_HZ, RADIO_CODING_RATE_MAX, RADIO_CODING_RATE_MIN,
    RADIO_FREQUENCY_MAX_KHZ, RADIO_FREQUENCY_MIN_KHZ, RADIO_SPREADING_FACTOR_MAX,
    RADIO_SPREADING_FACTOR_MIN,
};
use crate::settings::{LATITUDE_MAX_DEG, LATITUDE_MIN_DEG, LONGITUDE_MAX_DEG, LONGITUDE_MIN_DEG};
use std::num::IntErrorKind;

const FREQUENCY_MIN_MHZ: f64 = RADIO_FREQUENCY_MIN_KHZ as f64 / 1_000.0;
const FREQUENCY_MAX_MHZ: f64 = RADIO_FREQUENCY_MAX_KHZ as f64 / 1_000.0;
const BANDWIDTH_MIN_KHZ: f64 = RADIO_BANDWIDTH_MIN_HZ as f64 / 1_000.0;
const BANDWIDTH_MAX_KHZ: f64 = RADIO_BANDWIDTH_MAX_HZ as f64 / 1_000.0;
const MULTI_ACKS_MIN: u8 = 0;
const MULTI_ACKS_MAX: u8 = 1;
const PATH_HASH_MODE_MIN: u8 = 0;
const PATH_HASH_MODE_MAX: u8 = 2;

const CUSTOM_VAR_DUMP_KEY: &str = "custom";
const CUSTOM_VAR_ESCAPE_PREFIX: char = '_';
const MAX_CUSTOM_VAR_PAIR_BYTES: usize = 139;
const RADIO_FIELD_COUNT: usize = 4;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum CliLocalKey {
    Name,
    Lat,
    Lon,
    Tx,
    Radio,
    Freq,
    PublicKey,
    MultiAcks,
    PathHashMode,
    Bat,
}

impl CliLocalKey {
    pub const ALL: &'static [Self] = &[
        Self::Name,
        Self::Lat,
        Self::Lon,
        Self::Tx,
        Self::Radio,
        Self::Freq,
        Self::PublicKey,
        Self::MultiAcks,
        Self::PathHashMode,
        Self::Bat,
    ];

    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Name => "name",
            Self::Lat => "lat",
            Self::Lon => "lon",
            Self::Tx => "tx",
            Self::Radio => "radio",
            Self::Freq => "freq",
            Self::PublicKey => "public.key",
            Self::MultiAcks => "multi.acks",
            Self::PathHashMode => "path.hash.mode",
            Self::Bat => "bat",
        }
    }

    pub fn from_raw(raw: &str) -> Option<Self> {
        match raw {
            "name" => Some(Self::Name),
            "lat" => Some(Self::Lat),
            "lon" => Some(Self::Lon),
            "tx" => Some(Self::Tx),
            "radio" => Some(Self::Radio),
            "freq" => Some(Self::Freq),
            "public.key" => Some(Self::PublicKey),
            "multi.acks" => Some(Self::MultiAcks),
            "path.hash.mode" => Some(Self::PathHashMode),
            "bat" => Some(Self::Bat),
            _ => None,
        }
    }

    pub const fn is_settable(self) -> bool {
        !matches!(self, Self::PublicKey | Self::Bat)
    }
}

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum CliLocalCommand {
    Clock,
    ClockSync,
    Ver,
    Board,
    Advert {
        flood: bool,
    },
    Reboot,
    PowerOff,
    GetKey {
        key: CliLocalKey,
    },
    SetName {
        name: String,
    },
    SetLatitude {
        latitude: f64,
    },
    SetLongitude {
        longitude: f64,
    },
    SetTxPower {
        power: i8,
    },
    SetRadio {
        frequency_mhz: f64,
        bandwidth_khz: f64,
        spreading_factor: u8,
        coding_rate: u8,
    },
    SetFrequency {
        frequency_mhz: f64,
    },
    SetMultiAcks {
        value: u8,
    },
    SetPathHashMode {
        width: meshcore::RoutingHashWidth,
    },
    GetCustomVars,
    GetCustomVar {
        key: String,
    },
    SetCustomVar {
        key: String,
        value: String,
    },
}

impl CliLocalCommand {
    pub const fn requires_confirmation(&self) -> bool {
        matches!(
            self,
            Self::Reboot | Self::PowerOff | Self::SetRadio { .. } | Self::SetFrequency { .. }
        )
    }

    pub const fn display_name(&self) -> &'static str {
        match self {
            Self::Reboot => "reboot",
            Self::PowerOff => "poweroff",
            Self::SetRadio { .. } => "set radio",
            Self::SetFrequency { .. } => "set freq",
            _ => "",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum CliLocalUsage {
    Get,
    Set,
    SetRadio,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum CliLocalParseError {
    BadArguments { usage: CliLocalUsage },
    ValueOutOfRange,
    InvalidCustomVarToken,
}

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum CliLocalParseResult {
    NotLocal,
    Command { command: CliLocalCommand },
    Invalid { error: CliLocalParseError },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum CliCompletionTarget {
    Local,
    RemoteRepeater,
    RemoteRoom,
    RemoteSensor,
    RemoteRadio,
    RemoteUnion,
}

pub const RADIO_CLI_GET_SET_KEYS: &[&str] = &[
    "af",
    "dutycycle",
    "int.thresh",
    "cad",
    "radio.rxgain",
    "rxdelay",
    "agc.reset.interval",
    "txdelay",
    "direct.txdelay",
    RadioCliKey::TIMEZONE_OFFSET,
    RadioCliKey::WIFI_SSID,
    RadioCliKey::WIFI_PASSWORD,
    RadioCliKey::WIFI_ENABLED,
    "radio.fem.rxgain",
    "radio.fem.txgain",
    "fan",
    "ble.name",
    "adc.multiplier",
    "buzzer",
    "ui.show_clock",
    "ui.auto_off_delay",
    "ui.backlight_delay",
    "ui.backlight_on_keys",
    "ui.backlight_on_msgs",
    "ui.auto_off_blank",
    "ui.auto_off_keep_msgs",
    "ui.max_partial",
    "ui.nd_name",
    "ui.gps_action",
];

pub const RADIO_CLI_GET_ONLY_KEYS: &[&str] = &[RadioCliKey::WIFI_STATUS, RadioCliKey::WIFI_IP];

pub const RADIO_CLI_SET_ONLY_KEYS: &[&str] = &["pin", RadioCliKey::WIFI_CLEAR, "fan.lo", "fan.hi"];

const RADIO_CLI_MAPPED_VERBS: &[&str] = &[
    "clock",
    "ver",
    "board",
    "advert",
    "advert.zerohop",
    "floodadv",
    "reboot",
    "poweroff",
    "shutdown",
    "get",
    "set",
    "help",
    "clear",
    "session",
    "login",
    "logout",
    "nodes",
    "channels",
];

const BUILT_IN_COMMANDS: &[&str] = &["help", "clear"];
const SESSION_COMMANDS: &[&str] = &["session", "logout"];
const LOCAL_ONLY_COMMANDS: &[&str] = &["login", "nodes", "channels"];
const LOCAL_RADIO_COMMANDS: &[&str] = &[
    "advert",
    "advert.zerohop",
    "board",
    "clock",
    "floodadv",
    "get",
    "reboot",
    "set",
    "ver",
];
const RADIO_COMMANDS: &[&str] = &[
    "get", "set", "reboot", "poweroff", "shutdown", "board", "ver", "gps",
];
const REMOTE_RADIO_KEYS: &[&str] = &["name", "radio", "tx", "path.hash.mode", "multi.acks"];

const COMMON_CLI_COMMANDS: &[&str] = &[
    "ver",
    "board",
    "clock",
    "clkreboot",
    "get",
    "set",
    "sensor",
    "password",
    "log",
    "reboot",
    "poweroff",
    "shutdown",
    "power",
    "advert",
    "advert.zerohop",
    "setperm",
    "tempradio",
    "region",
    "gps",
    "powersaving",
    "start",
];
const REPEATER_ONLY_COMMANDS: &[&str] = &["neighbors", "neighbor.remove", "discover.neighbors"];
const ROOM_ONLY_COMMANDS: &[&str] = &["room.post"];
const SENSOR_ONLY_COMMANDS: &[&str] = &["io"];

const SESSION_SUBCOMMANDS: &[&str] = &["list", "local"];
const SENSOR_SUBCOMMANDS: &[&str] = &["get", "list", "set"];
const LOG_SUBCOMMANDS: &[&str] = &["start", "stop", "erase"];
const CLEAR_SUBCOMMANDS: &[&str] = &["stats"];
const CLOCK_SUBCOMMANDS: &[&str] = &["sync"];
const START_SUBCOMMANDS: &[&str] = &["ota"];

const REGION_SUBCOMMANDS: &[&str] = &[
    "get", "put", "remove", "allowf", "denyf", "home", "default", "save", "list", "def",
];

const COMMON_GPS_SUBCOMMANDS: &[&str] = &[
    "on",
    "off",
    "period",
    "firstfix",
    "fix",
    "sync",
    "once",
    "fix_stats",
    "diag",
    "guard",
    "fence",
    "ref",
];

const COMMON_CLI_GPS_EXTRA: &[&str] = &["setloc", "advert"];

const GPS_ADVERT_VALUES: &[&str] = &["none", "share", "prefs"];
const GPS_GUARD_VALUES: &[&str] = &["accept", "off", "on"];
const GPS_ONCE_VALUES: &[&str] = &["-s"];
const GPS_ACTION_VALUES: &[&str] = &["once", "toggle"];
const REGION_LIST_VALUES: &[&str] = &["allowed", "denied"];
const ON_OFF_VALUES: &[&str] = &["on", "off"];
const ZERO_ONE_VALUES: &[&str] = &["0", "1"];
const BRIDGE_SOURCE_VALUES: &[&str] = &["tx", "rx"];
const PATH_HASH_MODE_VALUES: &[&str] = &["0", "1", "2"];
const LOOP_DETECT_VALUES: &[&str] = &["off", "minimal", "moderate", "strict"];

const GET_SET_PARAMS: &[&str] = &[
    "acl",
    "name",
    "radio",
    "tx",
    "repeat",
    "lat",
    "lon",
    "af",
    "dutycycle",
    "flood.max",
    "flood.max.advert",
    "flood.max.unscoped",
    "int.thresh",
    "agc.reset.interval",
    "multi.acks",
    "advert.interval",
    "flood.advert.interval",
    "guest.password",
    "allow.read.only",
    "ro.password",
    "advert.loc",
    "rxdelay",
    "txdelay",
    "direct.txdelay",
    "bridge.enabled",
    "bridge.delay",
    "bridge.source",
    "bridge.baud",
    "bridge.secret",
    "bridge.type",
    "adc.multiplier",
    "public.key",
    "prv.key",
    "role",
    "freq",
    "path.hash.mode",
    "loop.detect",
    "bootloader.ver",
    "owner.info",
    "radio.rxgain",
    "radio.fem.rxgain",
    "radio.fem.txgain",
    "cad",
    "extra.sf",
    "bridge.channel",
    "pwrmgt.support",
    "pwrmgt.source",
    "pwrmgt.bootreason",
    "pwrmgt.bootmv",
];

const SERIAL_ONLY_GET_PARAMS: &[&str] = &["prv.key", "acl"];
const REMOTE_SET_EXCLUDED_PARAMS: &[&str] = &[
    "freq",
    "acl",
    "public.key",
    "role",
    "bridge.type",
    "bootloader.ver",
    "pwrmgt.support",
    "pwrmgt.source",
    "pwrmgt.bootreason",
    "pwrmgt.bootmv",
];
const ROOM_EXCLUDED_PARAMS: &[&str] = &["repeat", "ro.password"];

pub fn parse_cli_local_command(line: &str) -> CliLocalParseResult {
    let trimmed = line.trim();
    if trimmed.is_empty() {
        return CliLocalParseResult::NotLocal;
    }

    let (head, rest) = match trimmed.split_once(' ') {
        Some((head, rest)) => (head, rest),
        None => (trimmed, ""),
    };
    let command = head.to_ascii_lowercase();

    match command.as_str() {
        "clock" => {
            if rest.trim().eq_ignore_ascii_case("sync") {
                CliLocalParseResult::Command {
                    command: CliLocalCommand::ClockSync,
                }
            } else {
                CliLocalParseResult::Command {
                    command: CliLocalCommand::Clock,
                }
            }
        }
        "ver" => CliLocalParseResult::Command {
            command: CliLocalCommand::Ver,
        },
        "board" => CliLocalParseResult::Command {
            command: CliLocalCommand::Board,
        },
        "advert" | "floodadv" => CliLocalParseResult::Command {
            command: CliLocalCommand::Advert { flood: true },
        },
        "advert.zerohop" => CliLocalParseResult::Command {
            command: CliLocalCommand::Advert { flood: false },
        },
        "reboot" => CliLocalParseResult::Command {
            command: CliLocalCommand::Reboot,
        },
        "poweroff" | "shutdown" => CliLocalParseResult::Command {
            command: CliLocalCommand::PowerOff,
        },
        "get" => parse_get(rest),
        "set" => parse_set(rest),
        _ => CliLocalParseResult::NotLocal,
    }
}

fn is_valid_custom_var_key(key: &str) -> bool {
    !key.is_empty() && !key.contains(':') && !key.contains(',')
}

fn is_valid_custom_var_value(value: &str) -> bool {
    !value.contains(',')
}

fn stripped_custom_var_key(token: &str) -> &str {
    token
        .strip_prefix(CUSTOM_VAR_ESCAPE_PREFIX)
        .unwrap_or(token)
}

fn parse_get(rest: &str) -> CliLocalParseResult {
    let Some(raw_token) = rest.split(' ').find(|part| !part.is_empty()) else {
        return CliLocalParseResult::Invalid {
            error: CliLocalParseError::BadArguments {
                usage: CliLocalUsage::Get,
            },
        };
    };

    let lowered = raw_token.to_ascii_lowercase();
    if lowered == CUSTOM_VAR_DUMP_KEY {
        return CliLocalParseResult::Command {
            command: CliLocalCommand::GetCustomVars,
        };
    }
    if let Some(key) = CliLocalKey::from_raw(&lowered) {
        return CliLocalParseResult::Command {
            command: CliLocalCommand::GetKey { key },
        };
    }

    let key = stripped_custom_var_key(raw_token);
    if key.is_empty() {
        return CliLocalParseResult::Invalid {
            error: CliLocalParseError::BadArguments {
                usage: CliLocalUsage::Get,
            },
        };
    }
    if !is_valid_custom_var_key(key) {
        return CliLocalParseResult::Invalid {
            error: CliLocalParseError::InvalidCustomVarToken,
        };
    }
    CliLocalParseResult::Command {
        command: CliLocalCommand::GetCustomVar {
            key: key.to_owned(),
        },
    }
}

fn parse_set(rest: &str) -> CliLocalParseResult {
    let trimmed = rest.trim();
    if trimmed.is_empty() {
        return CliLocalParseResult::Invalid {
            error: CliLocalParseError::BadArguments {
                usage: CliLocalUsage::Set,
            },
        };
    }

    let (key_token, value) = match trimmed.split_once(' ') {
        Some((k, v)) => (k, v.trim()),
        None => (trimmed, ""),
    };

    let Some(key) = CliLocalKey::from_raw(&key_token.to_ascii_lowercase()) else {
        return parse_custom_var_set(key_token, value);
    };

    match key {
        CliLocalKey::Name => {
            if value.is_empty() {
                CliLocalParseResult::Invalid {
                    error: CliLocalParseError::BadArguments {
                        usage: CliLocalUsage::Set,
                    },
                }
            } else {
                CliLocalParseResult::Command {
                    command: CliLocalCommand::SetName {
                        name: value.to_owned(),
                    },
                }
            }
        }
        CliLocalKey::Lat => parse_f64_arg(value, LATITUDE_MIN_DEG, LATITUDE_MAX_DEG, |latitude| {
            CliLocalCommand::SetLatitude { latitude }
        }),
        CliLocalKey::Lon => {
            parse_f64_arg(value, LONGITUDE_MIN_DEG, LONGITUDE_MAX_DEG, |longitude| {
                CliLocalCommand::SetLongitude { longitude }
            })
        }
        CliLocalKey::Tx => parse_i8_arg(value, |power| CliLocalCommand::SetTxPower { power }),
        CliLocalKey::Radio => parse_set_radio(value),
        CliLocalKey::Freq => parse_f64_arg(
            value,
            FREQUENCY_MIN_MHZ,
            FREQUENCY_MAX_MHZ,
            |frequency_mhz| CliLocalCommand::SetFrequency { frequency_mhz },
        ),
        CliLocalKey::MultiAcks => parse_u8_arg(value, MULTI_ACKS_MIN, MULTI_ACKS_MAX, |value| {
            CliLocalCommand::SetMultiAcks { value }
        }),
        CliLocalKey::PathHashMode => {
            parse_u8_arg(value, PATH_HASH_MODE_MIN, PATH_HASH_MODE_MAX, |mode| {
                let width = meshcore::RoutingHashWidth::from_wire_mode(mode)
                    .unwrap_or(meshcore::RoutingHashWidth::OneByte);
                CliLocalCommand::SetPathHashMode { width }
            })
        }
        CliLocalKey::PublicKey | CliLocalKey::Bat => CliLocalParseResult::Invalid {
            error: CliLocalParseError::BadArguments {
                usage: CliLocalUsage::Set,
            },
        },
    }
}

fn parse_custom_var_set(key_token: &str, value: &str) -> CliLocalParseResult {
    let key = stripped_custom_var_key(key_token);
    if key.is_empty() || value.is_empty() {
        return CliLocalParseResult::Invalid {
            error: CliLocalParseError::BadArguments {
                usage: CliLocalUsage::Set,
            },
        };
    }
    let pair_bytes = key.len().saturating_add(1).saturating_add(value.len());
    if !is_valid_custom_var_key(key)
        || !is_valid_custom_var_value(value)
        || pair_bytes > MAX_CUSTOM_VAR_PAIR_BYTES
    {
        return CliLocalParseResult::Invalid {
            error: CliLocalParseError::InvalidCustomVarToken,
        };
    }
    CliLocalParseResult::Command {
        command: CliLocalCommand::SetCustomVar {
            key: key.to_owned(),
            value: value.to_owned(),
        },
    }
}

fn parse_f64_arg(
    value: &str,
    min: f64,
    max: f64,
    build: impl FnOnce(f64) -> CliLocalCommand,
) -> CliLocalParseResult {
    let Ok(parsed) = value.parse::<f64>() else {
        return CliLocalParseResult::Invalid {
            error: CliLocalParseError::BadArguments {
                usage: CliLocalUsage::Set,
            },
        };
    };
    if parsed.is_finite() && (min..=max).contains(&parsed) {
        CliLocalParseResult::Command {
            command: build(parsed),
        }
    } else {
        CliLocalParseResult::Invalid {
            error: CliLocalParseError::ValueOutOfRange,
        }
    }
}

fn parse_i64_or_range(value: &str, usage: CliLocalUsage) -> Result<i64, CliLocalParseError> {
    match value.parse::<i64>() {
        Ok(n) => Ok(n),
        Err(err)
            if matches!(
                err.kind(),
                IntErrorKind::PosOverflow | IntErrorKind::NegOverflow
            ) =>
        {
            Err(CliLocalParseError::ValueOutOfRange)
        }
        Err(_) => Err(CliLocalParseError::BadArguments { usage }),
    }
}

fn parse_i8_arg(value: &str, build: impl FnOnce(i8) -> CliLocalCommand) -> CliLocalParseResult {
    let parsed = match parse_i64_or_range(value, CliLocalUsage::Set) {
        Ok(n) => n,
        Err(error) => return CliLocalParseResult::Invalid { error },
    };
    match i8::try_from(parsed) {
        Ok(power) => CliLocalParseResult::Command {
            command: build(power),
        },
        Err(_) => CliLocalParseResult::Invalid {
            error: CliLocalParseError::ValueOutOfRange,
        },
    }
}

fn parse_u8_arg(
    value: &str,
    min: u8,
    max: u8,
    build: impl FnOnce(u8) -> CliLocalCommand,
) -> CliLocalParseResult {
    let parsed = match parse_i64_or_range(value, CliLocalUsage::Set) {
        Ok(n) => n,
        Err(error) => return CliLocalParseResult::Invalid { error },
    };
    match u8::try_from(parsed) {
        Ok(v) if (min..=max).contains(&v) => CliLocalParseResult::Command { command: build(v) },
        _ => CliLocalParseResult::Invalid {
            error: CliLocalParseError::ValueOutOfRange,
        },
    }
}

fn parse_set_radio(value: &str) -> CliLocalParseResult {
    let bad_args = CliLocalParseResult::Invalid {
        error: CliLocalParseError::BadArguments {
            usage: CliLocalUsage::SetRadio,
        },
    };
    let fields: Vec<&str> = value.split(',').map(str::trim).collect();
    if fields.len() != RADIO_FIELD_COUNT {
        return bad_args;
    }

    let Ok(freq) = fields[0].parse::<f64>() else {
        return bad_args;
    };
    let Ok(bw) = fields[1].parse::<f64>() else {
        return bad_args;
    };
    let sf = match parse_i64_or_range(fields[2], CliLocalUsage::SetRadio) {
        Ok(n) => Ok(n),
        Err(CliLocalParseError::ValueOutOfRange) => Err(CliLocalParseError::ValueOutOfRange),
        Err(_) => return bad_args,
    };
    let cr = match parse_i64_or_range(fields[3], CliLocalUsage::SetRadio) {
        Ok(n) => Ok(n),
        Err(CliLocalParseError::ValueOutOfRange) => Err(CliLocalParseError::ValueOutOfRange),
        Err(_) => return bad_args,
    };

    let (Ok(sf_raw), Ok(cr_raw)) = (sf, cr) else {
        return CliLocalParseResult::Invalid {
            error: CliLocalParseError::ValueOutOfRange,
        };
    };

    let freq_ok = freq.is_finite() && (FREQUENCY_MIN_MHZ..=FREQUENCY_MAX_MHZ).contains(&freq);
    let bw_ok = bw.is_finite() && (BANDWIDTH_MIN_KHZ..=BANDWIDTH_MAX_KHZ).contains(&bw);
    let sf_ok = u8::try_from(sf_raw)
        .ok()
        .filter(|v| (RADIO_SPREADING_FACTOR_MIN..=RADIO_SPREADING_FACTOR_MAX).contains(v));
    let cr_ok = u8::try_from(cr_raw)
        .ok()
        .filter(|v| (RADIO_CODING_RATE_MIN..=RADIO_CODING_RATE_MAX).contains(v));

    match (freq_ok, bw_ok, sf_ok, cr_ok) {
        (true, true, Some(spreading_factor), Some(coding_rate)) => CliLocalParseResult::Command {
            command: CliLocalCommand::SetRadio {
                frequency_mhz: freq,
                bandwidth_khz: bw,
                spreading_factor,
                coding_rate,
            },
        },
        _ => CliLocalParseResult::Invalid {
            error: CliLocalParseError::ValueOutOfRange,
        },
    }
}

pub fn cli_should_send_radio_cli(line: &str, allow_unmapped_verbs: bool) -> bool {
    let mut parts = line.split_whitespace();
    let Some(first_raw) = parts.next() else {
        return false;
    };
    let first = first_raw.to_ascii_lowercase();

    match first.as_str() {
        "gps" => true,
        "get" => {
            let Some(key_raw) = parts.next() else {
                return false;
            };
            if key_raw.starts_with(CUSTOM_VAR_ESCAPE_PREFIX) {
                return false;
            }
            let key = key_raw.to_ascii_lowercase();
            RADIO_CLI_GET_SET_KEYS.contains(&key.as_str())
                || RADIO_CLI_GET_ONLY_KEYS.contains(&key.as_str())
        }
        "set" => {
            let Some(key_raw) = parts.next() else {
                return false;
            };
            if key_raw.starts_with(CUSTOM_VAR_ESCAPE_PREFIX) {
                return false;
            }
            let key = key_raw.to_ascii_lowercase();
            RADIO_CLI_GET_SET_KEYS.contains(&key.as_str())
                || RADIO_CLI_SET_ONLY_KEYS.contains(&key.as_str())
        }
        _ => allow_unmapped_verbs && !RADIO_CLI_MAPPED_VERBS.contains(&first.as_str()),
    }
}

pub fn cli_completions(
    input: &str,
    target: CliCompletionTarget,
    include_session_commands: bool,
    radio_cli_enabled: bool,
    node_names: &[String],
    custom_var_keys: &[String],
) -> Vec<String> {
    let trimmed = input.trim();
    if trimmed.is_empty() {
        return available_commands(target, include_session_commands, radio_cli_enabled);
    }

    let parts: Vec<&str> = trimmed.split(' ').collect();
    let command = parts[0].to_ascii_lowercase();
    let ends_with_space = input.ends_with(' ');

    if parts.len() == 1 && !ends_with_space {
        return available_commands(target, include_session_commands, radio_cli_enabled)
            .into_iter()
            .filter(|cmd| cmd.starts_with(&command))
            .collect();
    }

    let arg_prefix = parts.get(1).map(|p| p.to_lowercase()).unwrap_or_default();
    complete_arguments(
        &command,
        &parts,
        &arg_prefix,
        ends_with_space,
        target,
        radio_cli_enabled,
        node_names,
        custom_var_keys,
    )
}

pub fn cli_apply_completion(
    suggestion: &str,
    input: &str,
    target: CliCompletionTarget,
    radio_cli_enabled: bool,
) -> String {
    let mut parts: Vec<&str> = input.split(' ').collect();
    parts.pop();
    parts.push(suggestion);
    let completed = parts.join(" ");
    let words: Vec<&str> = completed.split(' ').filter(|w| !w.is_empty()).collect();
    let command = words
        .first()
        .map(|w| w.to_ascii_lowercase())
        .unwrap_or_default();
    let is_app_command = BUILT_IN_COMMANDS.contains(&command.as_str())
        || SESSION_COMMANDS.contains(&command.as_str());
    let is_radio_cli = (target == CliCompletionTarget::RemoteRadio && !is_app_command)
        || (target == CliCompletionTarget::Local
            && radio_cli_enabled
            && cli_should_send_radio_cli(&completed, false));

    if !is_radio_cli {
        return format!("{completed} ");
    }

    let needs_argument = match command.as_str() {
        "get" => words.len() == 1,
        "set" => {
            words.len() == 1
                || (words.len() == 2 && !words[1].eq_ignore_ascii_case(RadioCliKey::WIFI_CLEAR))
        }
        _ => false,
    };

    if needs_argument {
        format!("{completed} ")
    } else {
        completed
    }
}

fn sorted_deduped(mut items: Vec<String>) -> Vec<String> {
    items.sort();
    items.dedup();
    items
}

fn filter_sorted(candidates: &[&str], prefix: &str) -> Vec<String> {
    sorted_deduped(
        candidates
            .iter()
            .copied()
            .filter(|c| c.starts_with(prefix))
            .map(str::to_owned)
            .collect(),
    )
}

fn available_commands(
    target: CliCompletionTarget,
    include_session_commands: bool,
    radio_cli_enabled: bool,
) -> Vec<String> {
    let mut commands: Vec<String> = BUILT_IN_COMMANDS.iter().map(|s| (*s).to_owned()).collect();

    if include_session_commands && target != CliCompletionTarget::RemoteSensor {
        commands.extend(SESSION_COMMANDS.iter().map(|s| (*s).to_owned()));
    }

    match target {
        CliCompletionTarget::Local => {
            commands.extend(LOCAL_ONLY_COMMANDS.iter().map(|s| (*s).to_owned()));
            commands.extend(LOCAL_RADIO_COMMANDS.iter().map(|s| (*s).to_owned()));
            if radio_cli_enabled {
                commands.push("gps".to_owned());
            }
        }
        CliCompletionTarget::RemoteSensor => {
            commands.extend(COMMON_CLI_COMMANDS.iter().map(|s| (*s).to_owned()));
            commands.extend(SENSOR_ONLY_COMMANDS.iter().map(|s| (*s).to_owned()));
        }
        CliCompletionTarget::RemoteRadio => {
            commands.extend(RADIO_COMMANDS.iter().map(|s| (*s).to_owned()));
        }
        CliCompletionTarget::RemoteRepeater => {
            commands.extend(COMMON_CLI_COMMANDS.iter().map(|s| (*s).to_owned()));
            commands.extend(REPEATER_ONLY_COMMANDS.iter().map(|s| (*s).to_owned()));
        }
        CliCompletionTarget::RemoteRoom => {
            commands.extend(COMMON_CLI_COMMANDS.iter().map(|s| (*s).to_owned()));
            commands.extend(ROOM_ONLY_COMMANDS.iter().map(|s| (*s).to_owned()));
        }
        CliCompletionTarget::RemoteUnion => {
            commands.extend(COMMON_CLI_COMMANDS.iter().map(|s| (*s).to_owned()));
            commands.extend(REPEATER_ONLY_COMMANDS.iter().map(|s| (*s).to_owned()));
            commands.extend(ROOM_ONLY_COMMANDS.iter().map(|s| (*s).to_owned()));
            commands.extend(SENSOR_ONLY_COMMANDS.iter().map(|s| (*s).to_owned()));
        }
    }

    sorted_deduped(commands)
}

#[allow(clippy::too_many_arguments)]
fn complete_arguments(
    command: &str,
    parts: &[&str],
    prefix: &str,
    ends_with_space: bool,
    target: CliCompletionTarget,
    radio_cli_enabled: bool,
    node_names: &[String],
    custom_var_keys: &[String],
) -> Vec<String> {
    let arg_position = if ends_with_space {
        parts.len()
    } else {
        parts.len().saturating_sub(1)
    };

    match command {
        "session" | "login" | "log" | "powersaving" | "clear" | "clock" | "start" => {
            if arg_position == 1 {
                complete_first_arg(command, prefix, node_names)
            } else {
                Vec::new()
            }
        }
        "get" => {
            if arg_position == 1 {
                complete_get_key(parts, prefix, target, radio_cli_enabled, custom_var_keys)
            } else {
                Vec::new()
            }
        }
        "set" => complete_set_args(
            arg_position,
            parts,
            prefix,
            target,
            radio_cli_enabled,
            custom_var_keys,
        ),
        "sensor" => {
            if arg_position == 1 && target != CliCompletionTarget::Local {
                filter_sorted(SENSOR_SUBCOMMANDS, prefix)
            } else {
                Vec::new()
            }
        }
        "gps" => {
            if uses_gps(target, radio_cli_enabled) {
                complete_gps_args(arg_position, parts, prefix, uses_common_cli_gps(target))
            } else {
                Vec::new()
            }
        }
        "region" => complete_region_args(arg_position, parts, prefix),
        _ => Vec::new(),
    }
}

fn complete_first_arg(command: &str, prefix: &str, node_names: &[String]) -> Vec<String> {
    match command {
        "session" => {
            let mut items: Vec<String> = SESSION_SUBCOMMANDS
                .iter()
                .copied()
                .filter(|s| s.starts_with(prefix))
                .map(str::to_owned)
                .collect();
            items.extend(
                node_names
                    .iter()
                    .filter(|name| name.to_lowercase().starts_with(prefix))
                    .cloned(),
            );
            sorted_deduped(items)
        }
        "login" => sorted_deduped(
            node_names
                .iter()
                .filter(|name| name.to_lowercase().starts_with(prefix))
                .cloned()
                .collect(),
        ),
        "log" => filter_sorted(LOG_SUBCOMMANDS, prefix),
        "powersaving" => filter_sorted(ON_OFF_VALUES, prefix),
        "clear" => filter_sorted(CLEAR_SUBCOMMANDS, prefix),
        "clock" => filter_sorted(CLOCK_SUBCOMMANDS, prefix),
        "start" => filter_sorted(START_SUBCOMMANDS, prefix),
        _ => Vec::new(),
    }
}

fn complete_get_key(
    parts: &[&str],
    prefix: &str,
    target: CliCompletionTarget,
    radio_cli_enabled: bool,
    custom_var_keys: &[String],
) -> Vec<String> {
    match target {
        CliCompletionTarget::Local => {
            let mut typed: Vec<&str> = CliLocalKey::ALL.iter().map(|k| k.as_str()).collect();
            typed.push(CUSTOM_VAR_DUMP_KEY);
            if radio_cli_enabled {
                typed.extend_from_slice(RADIO_CLI_GET_SET_KEYS);
                typed.extend_from_slice(RADIO_CLI_GET_ONLY_KEYS);
            }
            local_key_completions(&typed, parts, custom_var_keys)
        }
        CliCompletionTarget::RemoteRadio => radio_cli_keys(true, prefix),
        CliCompletionTarget::RemoteRepeater
        | CliCompletionTarget::RemoteRoom
        | CliCompletionTarget::RemoteSensor
        | CliCompletionTarget::RemoteUnion => {
            remote_get_set_keys(SERIAL_ONLY_GET_PARAMS, target, prefix)
        }
    }
}

fn complete_set_args(
    arg_position: usize,
    parts: &[&str],
    prefix: &str,
    target: CliCompletionTarget,
    radio_cli_enabled: bool,
    custom_var_keys: &[String],
) -> Vec<String> {
    if arg_position == 1 {
        return match target {
            CliCompletionTarget::Local => {
                let mut typed: Vec<&str> = CliLocalKey::ALL
                    .iter()
                    .copied()
                    .filter(|k| k.is_settable())
                    .map(CliLocalKey::as_str)
                    .collect();
                if radio_cli_enabled {
                    typed.extend_from_slice(RADIO_CLI_GET_SET_KEYS);
                    typed.extend_from_slice(RADIO_CLI_SET_ONLY_KEYS);
                }
                local_key_completions(&typed, parts, custom_var_keys)
            }
            CliCompletionTarget::RemoteRadio => radio_cli_keys(false, prefix),
            CliCompletionTarget::RemoteRepeater
            | CliCompletionTarget::RemoteRoom
            | CliCompletionTarget::RemoteSensor
            | CliCompletionTarget::RemoteUnion => {
                remote_get_set_keys(REMOTE_SET_EXCLUDED_PARAMS, target, prefix)
            }
        };
    }

    if arg_position == 2
        && let Some(param) = parts.get(1)
    {
        let value_prefix = parts.get(2).map(|p| p.to_lowercase()).unwrap_or_default();
        return complete_set_value(&param.to_ascii_lowercase(), &value_prefix);
    }

    Vec::new()
}

fn radio_cli_keys(is_get: bool, prefix: &str) -> Vec<String> {
    let mut keys: Vec<&str> = Vec::new();
    keys.extend_from_slice(RADIO_CLI_GET_SET_KEYS);
    keys.extend_from_slice(REMOTE_RADIO_KEYS);
    if is_get {
        keys.extend_from_slice(RADIO_CLI_GET_ONLY_KEYS);
        keys.push("freq");
    } else {
        keys.extend_from_slice(RADIO_CLI_SET_ONLY_KEYS);
    }
    filter_sorted(&keys, prefix)
}

fn remote_get_set_keys(
    excluded: &[&str],
    target: CliCompletionTarget,
    prefix: &str,
) -> Vec<String> {
    sorted_deduped(
        GET_SET_PARAMS
            .iter()
            .copied()
            .filter(|param| !excluded.contains(param))
            .filter(|param| {
                target != CliCompletionTarget::RemoteRoom || !ROOM_EXCLUDED_PARAMS.contains(param)
            })
            .filter(|param| param.starts_with(prefix))
            .map(str::to_owned)
            .collect(),
    )
}

fn local_key_completions(
    typed: &[&str],
    parts: &[&str],
    custom_var_keys: &[String],
) -> Vec<String> {
    let lowered = parts.get(1).map(|p| p.to_lowercase()).unwrap_or_default();
    let mut matches: Vec<String> = typed
        .iter()
        .copied()
        .filter(|k| k.starts_with(&lowered))
        .map(str::to_owned)
        .collect();
    matches.extend(
        custom_var_keys
            .iter()
            .filter(|k| k.to_lowercase().starts_with(&lowered))
            .cloned(),
    );
    sorted_deduped(matches)
}

fn complete_set_value(param: &str, prefix: &str) -> Vec<String> {
    match param {
        "path.hash.mode" => filter_sorted(PATH_HASH_MODE_VALUES, prefix),
        "loop.detect" => filter_sorted(LOOP_DETECT_VALUES, prefix),
        "repeat" | "allow.read.only" | "bridge.enabled" | "radio.rxgain" | "radio.fem.rxgain"
        | "radio.fem.txgain" | "cad" | "buzzer" => filter_sorted(ON_OFF_VALUES, prefix),
        "multi.acks"
        | "wifi.enabled"
        | "ui.show_clock"
        | "ui.backlight_on_keys"
        | "ui.backlight_on_msgs"
        | "ui.auto_off_blank"
        | "ui.auto_off_keep_msgs"
        | "ui.nd_name" => filter_sorted(ZERO_ONE_VALUES, prefix),
        "bridge.source" => filter_sorted(BRIDGE_SOURCE_VALUES, prefix),
        "advert.loc" => filter_sorted(GPS_ADVERT_VALUES, prefix),
        "ui.gps_action" => filter_sorted(GPS_ACTION_VALUES, prefix),
        _ => Vec::new(),
    }
}

fn complete_region_args(arg_position: usize, parts: &[&str], prefix: &str) -> Vec<String> {
    match arg_position {
        1 => filter_sorted(REGION_SUBCOMMANDS, prefix),
        2 if parts
            .get(1)
            .is_some_and(|sub| sub.eq_ignore_ascii_case("list")) =>
        {
            let value_prefix = parts.get(2).map(|p| p.to_lowercase()).unwrap_or_default();
            filter_sorted(REGION_LIST_VALUES, &value_prefix)
        }
        _ => Vec::new(),
    }
}

fn complete_gps_args(
    arg_position: usize,
    parts: &[&str],
    prefix: &str,
    common_cli: bool,
) -> Vec<String> {
    match arg_position {
        1 => {
            let mut subcommands: Vec<&str> = COMMON_GPS_SUBCOMMANDS.to_vec();
            if common_cli {
                subcommands.extend_from_slice(COMMON_CLI_GPS_EXTRA);
            }
            filter_sorted(&subcommands, prefix)
        }
        2 => {
            let Some(sub) = parts.get(1) else {
                return Vec::new();
            };
            let value_prefix = parts.get(2).map(|p| p.to_lowercase()).unwrap_or_default();
            match sub.to_ascii_lowercase().as_str() {
                "advert" if common_cli => filter_sorted(GPS_ADVERT_VALUES, &value_prefix),
                "guard" => filter_sorted(GPS_GUARD_VALUES, &value_prefix),
                "once" => filter_sorted(GPS_ONCE_VALUES, &value_prefix),
                _ => Vec::new(),
            }
        }
        _ => Vec::new(),
    }
}

const fn uses_gps(target: CliCompletionTarget, radio_cli_enabled: bool) -> bool {
    match target {
        CliCompletionTarget::Local => radio_cli_enabled,
        _ => true,
    }
}

const fn uses_common_cli_gps(target: CliCompletionTarget) -> bool {
    !matches!(
        target,
        CliCompletionTarget::Local | CliCompletionTarget::RemoteRadio
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    fn cmd(command: CliLocalCommand) -> CliLocalParseResult {
        CliLocalParseResult::Command { command }
    }

    fn inv(error: CliLocalParseError) -> CliLocalParseResult {
        CliLocalParseResult::Invalid { error }
    }

    fn complete(
        input: &str,
        target: CliCompletionTarget,
        include_session: bool,
        radio_cli: bool,
    ) -> Vec<String> {
        cli_completions(input, target, include_session, radio_cli, &[], &[])
    }

    #[test]
    fn parses_valid_local_commands_and_confirmation_metadata() {
        let cases = [
            ("clock", CliLocalCommand::Clock),
            ("CLOCK", CliLocalCommand::Clock),
            ("clock sync", CliLocalCommand::ClockSync),
            ("clock SYNC", CliLocalCommand::ClockSync),
            ("ver", CliLocalCommand::Ver),
            ("board", CliLocalCommand::Board),
            ("advert", CliLocalCommand::Advert { flood: true }),
            ("advert.zerohop", CliLocalCommand::Advert { flood: false }),
            ("floodadv", CliLocalCommand::Advert { flood: true }),
            ("reboot", CliLocalCommand::Reboot),
            ("poweroff", CliLocalCommand::PowerOff),
            ("shutdown", CliLocalCommand::PowerOff),
            (
                "get name",
                CliLocalCommand::GetKey {
                    key: CliLocalKey::Name,
                },
            ),
            (
                "get bat",
                CliLocalCommand::GetKey {
                    key: CliLocalKey::Bat,
                },
            ),
            (
                "get public.key",
                CliLocalCommand::GetKey {
                    key: CliLocalKey::PublicKey,
                },
            ),
            (
                "get multi.acks",
                CliLocalCommand::GetKey {
                    key: CliLocalKey::MultiAcks,
                },
            ),
            (
                "get path.hash.mode",
                CliLocalCommand::GetKey {
                    key: CliLocalKey::PathHashMode,
                },
            ),
            (
                "GET RADIO",
                CliLocalCommand::GetKey {
                    key: CliLocalKey::Radio,
                },
            ),
            (
                "set name Field Node 3",
                CliLocalCommand::SetName {
                    name: "Field Node 3".into(),
                },
            ),
            (
                "set name  Mixed CASE  ",
                CliLocalCommand::SetName {
                    name: "Mixed CASE".into(),
                },
            ),
            ("set tx 22", CliLocalCommand::SetTxPower { power: 22 }),
            ("set tx -9", CliLocalCommand::SetTxPower { power: -9 }),
            ("set tx -128", CliLocalCommand::SetTxPower { power: -128 }),
            ("set tx 127", CliLocalCommand::SetTxPower { power: 127 }),
            (
                "set lat 47.49",
                CliLocalCommand::SetLatitude { latitude: 47.49 },
            ),
            (
                "set lon -120.33",
                CliLocalCommand::SetLongitude { longitude: -120.33 },
            ),
            (
                "set freq 869.525",
                CliLocalCommand::SetFrequency {
                    frequency_mhz: 869.525,
                },
            ),
            (
                "set multi.acks 1",
                CliLocalCommand::SetMultiAcks { value: 1 },
            ),
            (
                "set path.hash.mode 2",
                CliLocalCommand::SetPathHashMode {
                    width: meshcore::RoutingHashWidth::ThreeByte,
                },
            ),
            (
                "set radio 869.525,250,11,5",
                CliLocalCommand::SetRadio {
                    frequency_mhz: 869.525,
                    bandwidth_khz: 250.0,
                    spreading_factor: 11,
                    coding_rate: 5,
                },
            ),
            (
                "set radio 869.525, 250, 11, 5",
                CliLocalCommand::SetRadio {
                    frequency_mhz: 869.525,
                    bandwidth_khz: 250.0,
                    spreading_factor: 11,
                    coding_rate: 5,
                },
            ),
            (
                "set radio 150,7,5,5",
                CliLocalCommand::SetRadio {
                    frequency_mhz: 150.0,
                    bandwidth_khz: 7.0,
                    spreading_factor: 5,
                    coding_rate: 5,
                },
            ),
            (
                "set radio 2500,500,12,8",
                CliLocalCommand::SetRadio {
                    frequency_mhz: 2500.0,
                    bandwidth_khz: 500.0,
                    spreading_factor: 12,
                    coding_rate: 8,
                },
            ),
        ];

        for (line, expected) in cases {
            assert_eq!(parse_cli_local_command(line), cmd(expected), "line: {line}");
        }

        assert!(CliLocalCommand::Reboot.requires_confirmation());
        assert_eq!(CliLocalCommand::Reboot.display_name(), "reboot");
        assert!(CliLocalCommand::PowerOff.requires_confirmation());
        assert_eq!(CliLocalCommand::PowerOff.display_name(), "poweroff");
        assert!(
            CliLocalCommand::SetFrequency {
                frequency_mhz: 869.5
            }
            .requires_confirmation()
        );
        assert_eq!(
            CliLocalCommand::SetFrequency {
                frequency_mhz: 869.5
            }
            .display_name(),
            "set freq"
        );
        assert!(
            CliLocalCommand::SetRadio {
                frequency_mhz: 869.5,
                bandwidth_khz: 250.0,
                spreading_factor: 11,
                coding_rate: 5,
            }
            .requires_confirmation()
        );
        assert_eq!(
            CliLocalCommand::SetRadio {
                frequency_mhz: 869.5,
                bandwidth_khz: 250.0,
                spreading_factor: 11,
                coding_rate: 5,
            }
            .display_name(),
            "set radio"
        );
        assert!(!CliLocalCommand::SetTxPower { power: 22 }.requires_confirmation());
        assert!(!CliLocalCommand::Clock.requires_confirmation());
        assert_eq!(CliLocalCommand::Clock.display_name(), "");
    }

    #[test]
    fn non_local_commands_and_error_paths_classify_precisely() {
        for line in [
            "",
            "   ",
            "help",
            "clear",
            "session list",
            "login node",
            "logout",
            "nodes",
            "channels",
            "wat",
            "sensor list",
            "sensor get gps",
            "sensor set gps 1",
        ] {
            assert_eq!(
                parse_cli_local_command(line),
                CliLocalParseResult::NotLocal,
                "line: {line}"
            );
        }

        for line in ["get", "get   ", "get _"] {
            assert_eq!(
                parse_cli_local_command(line),
                inv(CliLocalParseError::BadArguments {
                    usage: CliLocalUsage::Get
                }),
                "line: {line}"
            );
        }

        for line in [
            "set",
            "set name",
            "set name    ",
            "set public.key abcd",
            "set bat 42",
            "set tx abc",
            "set lat notanumber",
            "set freq xyz",
            "set gps",
            "set gps   ",
            "set _ 1",
        ] {
            assert_eq!(
                parse_cli_local_command(line),
                inv(CliLocalParseError::BadArguments {
                    usage: CliLocalUsage::Set
                }),
                "line: {line}"
            );
        }

        for line in [
            "set tx 200",
            "set tx -129",
            "set tx 99999999999999999999999999",
            "set lat 200",
            "set lat -90.0001",
            "set lat NaN",
            "set lat inf",
            "set lat -inf",
            "set lon -300",
            "set lon 180.1",
            "set lon NaN",
            "set freq 3000",
            "set freq 149.9",
            "set freq NaN",
            "set freq inf",
            "set multi.acks 5",
            "set multi.acks -1",
            "set path.hash.mode 9",
            "set path.hash.mode -1",
        ] {
            assert_eq!(
                parse_cli_local_command(line),
                inv(CliLocalParseError::ValueOutOfRange),
                "line: {line}"
            );
        }

        for line in [
            "set radio 869.525",
            "set radio 869.525,250,11",
            "set radio a,b,c,d",
            "set radio 869.525,,11,5",
        ] {
            assert_eq!(
                parse_cli_local_command(line),
                inv(CliLocalParseError::BadArguments {
                    usage: CliLocalUsage::SetRadio
                }),
                "line: {line}"
            );
        }

        for line in [
            "set radio 3000,250,11,5",
            "set radio 149.9,250,11,5",
            "set radio NaN,250,11,5",
            "set radio 869.525,600,11,5",
            "set radio 869.525,6.9,11,5",
            "set radio 869.525,inf,11,5",
            "set radio 869.525,250,3,5",
            "set radio 869.525,250,13,5",
            "set radio 869.525,250,-1,5",
            "set radio 869.525,250,11,9",
            "set radio 869.525,250,11,4",
        ] {
            assert_eq!(
                parse_cli_local_command(line),
                inv(CliLocalParseError::ValueOutOfRange),
                "line: {line}"
            );
        }
    }

    #[test]
    fn custom_var_fallthrough_escape_and_utf8_byte_budget() {
        for (line, expected) in [
            ("get custom", CliLocalCommand::GetCustomVars),
            ("GET CUSTOM", CliLocalCommand::GetCustomVars),
            (
                "get gps",
                CliLocalCommand::GetCustomVar { key: "gps".into() },
            ),
            (
                "get GPS",
                CliLocalCommand::GetCustomVar { key: "GPS".into() },
            ),
            (
                "get gps extra",
                CliLocalCommand::GetCustomVar { key: "gps".into() },
            ),
            (
                "get _tx",
                CliLocalCommand::GetCustomVar { key: "tx".into() },
            ),
            (
                "get _custom",
                CliLocalCommand::GetCustomVar {
                    key: "custom".into(),
                },
            ),
            (
                "get __x",
                CliLocalCommand::GetCustomVar { key: "_x".into() },
            ),
            (
                "set gps 1",
                CliLocalCommand::SetCustomVar {
                    key: "gps".into(),
                    value: "1".into(),
                },
            ),
            (
                "set gps_interval 60",
                CliLocalCommand::SetCustomVar {
                    key: "gps_interval".into(),
                    value: "60".into(),
                },
            ),
            (
                "set label Field Node 3",
                CliLocalCommand::SetCustomVar {
                    key: "label".into(),
                    value: "Field Node 3".into(),
                },
            ),
            (
                "set url a:b",
                CliLocalCommand::SetCustomVar {
                    key: "url".into(),
                    value: "a:b".into(),
                },
            ),
            (
                "set wifi_ssid MyNetwork",
                CliLocalCommand::SetCustomVar {
                    key: "wifi_ssid".into(),
                    value: "MyNetwork".into(),
                },
            ),
            (
                "set wifi_ssid -",
                CliLocalCommand::SetCustomVar {
                    key: "wifi_ssid".into(),
                    value: "-".into(),
                },
            ),
            (
                "set _tx 22",
                CliLocalCommand::SetCustomVar {
                    key: "tx".into(),
                    value: "22".into(),
                },
            ),
        ] {
            assert_eq!(parse_cli_local_command(line), cmd(expected), "line: {line}");
        }

        assert_eq!(
            parse_cli_local_command("get tx"),
            cmd(CliLocalCommand::GetKey {
                key: CliLocalKey::Tx
            })
        );
        assert_eq!(
            parse_cli_local_command("set TX 22"),
            cmd(CliLocalCommand::SetTxPower { power: 22 })
        );

        for line in [
            "set a,b 1",
            "set a:b 1",
            "set gps 1,2",
            "get bad:key",
            "get bad,key",
        ] {
            assert_eq!(
                parse_cli_local_command(line),
                inv(CliLocalParseError::InvalidCustomVarToken),
                "line: {line}"
            );
        }

        let over_value = format!("a{}", "é".repeat(69));
        assert_eq!(format!("k:{over_value}").len(), 141);
        assert_eq!(
            parse_cli_local_command(&format!("set k {over_value}")),
            inv(CliLocalParseError::InvalidCustomVarToken)
        );

        let at_limit = format!("a{}", "é".repeat(68));
        assert_eq!(format!("k:{at_limit}").len(), 139);
        assert_eq!(
            parse_cli_local_command(&format!("set k {at_limit}")),
            cmd(CliLocalCommand::SetCustomVar {
                key: "k".into(),
                value: at_limit,
            })
        );
    }

    #[test]
    fn radio_cli_passthrough_handles_get_set_splits_escapes_and_unmapped_policy() {
        for allow_unmapped in [false, true] {
            assert!(cli_should_send_radio_cli(
                "GET RADIO.RXGAIN",
                allow_unmapped
            ));
            assert!(cli_should_send_radio_cli(
                "get  radio.rxgain",
                allow_unmapped
            ));
            assert!(cli_should_send_radio_cli(
                "set radio.rxgain on",
                allow_unmapped
            ));
            assert!(!cli_should_send_radio_cli("get radio.rxps", allow_unmapped));
            assert!(!cli_should_send_radio_cli(
                "set radio.rxps balanced",
                allow_unmapped
            ));
            assert!(cli_should_send_radio_cli("get cad", allow_unmapped));
            assert!(cli_should_send_radio_cli("set cad on", allow_unmapped));
            assert!(cli_should_send_radio_cli("set wifi.clear", allow_unmapped));
            assert!(cli_should_send_radio_cli(
                "set wifi.ssid lab",
                allow_unmapped
            ));
            assert!(cli_should_send_radio_cli("get wifi.pwd", allow_unmapped));
            assert!(cli_should_send_radio_cli(
                "set wifi.pwd secret",
                allow_unmapped
            ));
            assert!(cli_should_send_radio_cli("get wifi.status", allow_unmapped));
            assert!(cli_should_send_radio_cli("get wifi.ip", allow_unmapped));
            assert!(cli_should_send_radio_cli("set pin 123456", allow_unmapped));
            assert!(cli_should_send_radio_cli("get fan", allow_unmapped));
            assert!(cli_should_send_radio_cli("set fan.lo 40", allow_unmapped));
            assert!(cli_should_send_radio_cli("set fan.hi 55", allow_unmapped));
            assert!(cli_should_send_radio_cli("get af", allow_unmapped));
            assert!(cli_should_send_radio_cli("get dutycycle", allow_unmapped));
            assert!(cli_should_send_radio_cli(
                "get radio.rxgain",
                allow_unmapped
            ));
            assert!(cli_should_send_radio_cli("get rxdelay", allow_unmapped));

            assert!(!cli_should_send_radio_cli("", allow_unmapped));
            assert!(!cli_should_send_radio_cli("   ", allow_unmapped));
            assert!(!cli_should_send_radio_cli("get", allow_unmapped));
            assert!(!cli_should_send_radio_cli("set", allow_unmapped));
            assert!(!cli_should_send_radio_cli(
                "set wifi_ssid lab",
                allow_unmapped
            ));
            assert!(!cli_should_send_radio_cli("get _cad", allow_unmapped));
            assert!(!cli_should_send_radio_cli(
                "get _radio.rxps",
                allow_unmapped
            ));
            assert!(!cli_should_send_radio_cli(
                "set _radio.rxps kept",
                allow_unmapped
            ));
            assert!(!cli_should_send_radio_cli("get name", allow_unmapped));
            assert!(!cli_should_send_radio_cli(
                "set wifi.status up",
                allow_unmapped
            ));
            assert!(!cli_should_send_radio_cli("get wifi.clear", allow_unmapped));
            assert!(!cli_should_send_radio_cli("get pin", allow_unmapped));
            assert!(!cli_should_send_radio_cli("get fan.lo", allow_unmapped));
            assert!(!cli_should_send_radio_cli("reboot", allow_unmapped));
            assert!(!cli_should_send_radio_cli("poweroff", allow_unmapped));
            assert!(!cli_should_send_radio_cli("shutdown", allow_unmapped));
            assert!(!cli_should_send_radio_cli("logout", allow_unmapped));

            for key in [
                "ble.name",
                "adc.multiplier",
                "buzzer",
                "ui.show_clock",
                "ui.auto_off_delay",
                "ui.backlight_delay",
                "ui.backlight_on_keys",
                "ui.backlight_on_msgs",
                "ui.auto_off_blank",
                "ui.auto_off_keep_msgs",
                "ui.max_partial",
                "ui.nd_name",
                "ui.gps_action",
            ] {
                assert!(
                    cli_should_send_radio_cli(&format!("get {key}"), allow_unmapped),
                    "get {key}"
                );
                assert!(
                    cli_should_send_radio_cli(&format!("set {key} 1"), allow_unmapped),
                    "set {key}"
                );
            }
        }

        assert!(cli_should_send_radio_cli("blarg", true));
        assert!(cli_should_send_radio_cli("gps", true));
        assert!(cli_should_send_radio_cli("gps period 300", true));
        assert!(cli_should_send_radio_cli("gps once -s", true));
        assert!(cli_should_send_radio_cli("gps guard accept", true));

        assert!(!cli_should_send_radio_cli("blarg", false));
        assert!(cli_should_send_radio_cli("gps", false));
    }

    #[test]
    fn completions_respect_target_scope_dedup_and_union_vs_repeater_modes() {
        let local = complete("", CliCompletionTarget::Local, true, false);
        for present in [
            "help", "clear", "login", "session", "clock", "ver", "board", "reboot", "floodadv",
        ] {
            assert!(local.contains(&present.to_owned()), "missing {present}");
        }
        for absent in [
            "neighbors",
            "password",
            "setperm",
            "poweroff",
            "shutdown",
            "power",
            "gps",
            "room.post",
        ] {
            assert!(!local.contains(&absent.to_owned()), "unexpected {absent}");
        }

        let repeater = complete("", CliCompletionTarget::RemoteRepeater, false, false);
        assert!(repeater.contains(&"discover.neighbors".to_owned()));
        assert!(repeater.contains(&"region".to_owned()));
        assert!(repeater.contains(&"power".to_owned()));
        assert!(repeater.contains(&"poweroff".to_owned()));
        assert!(repeater.contains(&"shutdown".to_owned()));
        assert!(!repeater.contains(&"room.post".to_owned()));
        assert!(!repeater.contains(&"io".to_owned()));
        assert!(!repeater.contains(&"session".to_owned()));
        assert!(!repeater.contains(&"logout".to_owned()));
        assert_eq!(repeater.iter().filter(|s| s.as_str() == "clear").count(), 1);
        let mut deduped = repeater.clone();
        deduped.dedup();
        assert_eq!(repeater, deduped);

        let room = complete("", CliCompletionTarget::RemoteRoom, false, false);
        assert!(room.contains(&"room.post".to_owned()));
        assert!(room.contains(&"power".to_owned()));
        assert!(room.contains(&"poweroff".to_owned()));
        assert!(room.contains(&"shutdown".to_owned()));
        assert!(!room.contains(&"discover.neighbors".to_owned()));
        assert!(!room.contains(&"neighbors".to_owned()));
        assert!(!room.contains(&"neighbor.remove".to_owned()));
        assert!(!room.contains(&"io".to_owned()));
        assert_eq!(room.iter().filter(|s| s.as_str() == "clear").count(), 1);
        assert!(complete("set re", CliCompletionTarget::RemoteRoom, true, false).is_empty());
        assert!(
            !complete("get ", CliCompletionTarget::RemoteRoom, true, false)
                .contains(&"repeat".to_owned())
        );
        assert!(
            !complete("get ", CliCompletionTarget::RemoteRoom, true, false)
                .contains(&"ro.password".to_owned())
        );
        assert!(
            !complete("set ", CliCompletionTarget::RemoteRoom, true, false)
                .contains(&"ro.password".to_owned())
        );

        let union = complete("", CliCompletionTarget::RemoteUnion, true, false);
        assert!(union.contains(&"room.post".to_owned()));
        assert!(union.contains(&"io".to_owned()));
        assert!(union.contains(&"power".to_owned()));
        assert!(union.contains(&"session".to_owned()));
        assert!(union.contains(&"logout".to_owned()));
        assert_eq!(union.iter().filter(|s| s.as_str() == "clear").count(), 1);
        assert!(
            complete("set re", CliCompletionTarget::RemoteUnion, true, false)
                .contains(&"repeat".to_owned())
        );

        let sensor = complete("", CliCompletionTarget::RemoteSensor, true, false);
        assert!(sensor.contains(&"sensor".to_owned()));
        assert!(sensor.contains(&"io".to_owned()));
        assert!(sensor.contains(&"setperm".to_owned()));
        assert!(sensor.contains(&"reboot".to_owned()));
        assert!(sensor.contains(&"poweroff".to_owned()));
        assert!(sensor.contains(&"shutdown".to_owned()));
        assert!(!sensor.contains(&"session".to_owned()));
        assert!(!sensor.contains(&"logout".to_owned()));
        assert!(!sensor.contains(&"neighbors".to_owned()));
        assert!(!sensor.contains(&"room.post".to_owned()));
        assert!(sensor.contains(&"region".to_owned()));
        assert!(sensor.contains(&"log".to_owned()));
        assert!(sensor.contains(&"start".to_owned()));
        assert_eq!(
            complete("log ", CliCompletionTarget::RemoteSensor, true, false),
            vec!["erase", "start", "stop"]
        );
        let sensor_get = complete("get ", CliCompletionTarget::RemoteSensor, true, false);
        assert!(sensor_get.contains(&"ro.password".to_owned()));
        assert!(sensor_get.contains(&"guest.password".to_owned()));
        assert!(sensor_get.contains(&"advert.loc".to_owned()));
        assert!(sensor_get.contains(&"owner.info".to_owned()));

        let radio = complete("", CliCompletionTarget::RemoteRadio, false, false);
        assert!(radio.contains(&"get".to_owned()));
        assert!(radio.contains(&"poweroff".to_owned()));
        assert!(radio.contains(&"shutdown".to_owned()));
        assert!(radio.contains(&"gps".to_owned()));
        assert!(!radio.contains(&"room.post".to_owned()));
        assert!(!radio.contains(&"neighbors".to_owned()));
        let radio_get = complete("get ", CliCompletionTarget::RemoteRadio, true, false);
        assert!(radio_get.contains(&"wifi.status".to_owned()));
        assert!(radio_get.contains(&"name".to_owned()));
        assert!(radio_get.contains(&"freq".to_owned()));
        assert!(radio_get.contains(&"ble.name".to_owned()));
        let radio_set = complete("set ", CliCompletionTarget::RemoteRadio, true, false);
        assert!(radio_set.contains(&"pin".to_owned()));
        assert!(radio_set.contains(&"radio".to_owned()));
        assert!(!radio_set.contains(&"freq".to_owned()));
    }

    #[test]
    fn completions_handle_parameters_values_gps_region_dynamic_lists_and_arity() {
        assert_eq!(
            complete("get pwrmgt.", CliCompletionTarget::RemoteUnion, true, false),
            vec![
                "pwrmgt.bootmv",
                "pwrmgt.bootreason",
                "pwrmgt.source",
                "pwrmgt.support"
            ]
        );
        assert!(
            !complete("get ", CliCompletionTarget::RemoteUnion, true, false)
                .contains(&"prv.key".to_owned())
        );
        assert!(
            !complete("get ", CliCompletionTarget::RemoteUnion, true, false)
                .contains(&"acl".to_owned())
        );
        assert!(
            complete("get ", CliCompletionTarget::RemoteUnion, true, false)
                .contains(&"freq".to_owned())
        );
        assert!(
            !complete("set ", CliCompletionTarget::RemoteUnion, true, false)
                .contains(&"freq".to_owned())
        );
        assert!(
            complete("set ", CliCompletionTarget::RemoteUnion, true, false)
                .contains(&"prv.key".to_owned())
        );

        assert_eq!(
            complete(
                "set loop.detect ",
                CliCompletionTarget::RemoteUnion,
                true,
                false
            ),
            vec!["minimal", "moderate", "off", "strict"]
        );
        assert_eq!(
            complete(
                "set loop.detect m",
                CliCompletionTarget::RemoteUnion,
                true,
                false
            ),
            vec!["minimal", "moderate"]
        );
        assert_eq!(
            complete(
                "set path.hash.mode ",
                CliCompletionTarget::RemoteUnion,
                true,
                false
            ),
            vec!["0", "1", "2"]
        );
        assert_eq!(
            complete(
                "set bridge.source ",
                CliCompletionTarget::RemoteUnion,
                true,
                false
            ),
            vec!["rx", "tx"]
        );
        assert_eq!(
            complete(
                "set advert.loc ",
                CliCompletionTarget::RemoteSensor,
                true,
                false
            ),
            vec!["none", "prefs", "share"]
        );
        assert_eq!(
            complete(
                "set ui.gps_action ",
                CliCompletionTarget::RemoteRadio,
                true,
                false
            ),
            vec!["once", "toggle"]
        );
        assert_eq!(
            complete("set buzzer ", CliCompletionTarget::Local, true, true),
            vec!["off", "on"]
        );
        assert_eq!(
            complete("set wifi.enabled ", CliCompletionTarget::Local, true, true),
            vec!["0", "1"]
        );

        assert_eq!(
            complete(
                "region list ",
                CliCompletionTarget::RemoteUnion,
                true,
                false
            ),
            vec!["allowed", "denied"]
        );
        assert_eq!(
            complete(
                "region list a",
                CliCompletionTarget::RemoteUnion,
                true,
                false
            ),
            vec!["allowed"]
        );
        assert!(
            complete(
                "region list allowed ",
                CliCompletionTarget::RemoteUnion,
                true,
                false
            )
            .is_empty()
        );
        assert!(complete("region get ", CliCompletionTarget::RemoteUnion, true, false).is_empty());

        assert!(complete("gps ", CliCompletionTarget::Local, true, false).is_empty());
        let local_gps = complete("gps ", CliCompletionTarget::Local, true, true);
        let radio_gps = complete("gps ", CliCompletionTarget::RemoteRadio, true, false);
        for gps in [&local_gps, &radio_gps] {
            assert!(gps.contains(&"period".to_owned()));
            assert!(gps.contains(&"guard".to_owned()));
            assert!(gps.contains(&"once".to_owned()));
            assert!(!gps.contains(&"setloc".to_owned()));
            assert!(!gps.contains(&"advert".to_owned()));
        }
        assert!(complete("gps advert ", CliCompletionTarget::Local, true, true).is_empty());
        assert_eq!(
            complete("GPS ADVERT ", CliCompletionTarget::RemoteUnion, true, false),
            vec!["none", "prefs", "share"]
        );
        assert_eq!(
            complete("gps guard ", CliCompletionTarget::RemoteSensor, true, false),
            vec!["accept", "off", "on"]
        );
        assert_eq!(
            complete("gps once ", CliCompletionTarget::RemoteUnion, true, false),
            vec!["-s"]
        );
        assert!(
            complete(
                "gps once -s ",
                CliCompletionTarget::RemoteUnion,
                true,
                false
            )
            .is_empty()
        );
        assert_eq!(
            complete("sensor ", CliCompletionTarget::RemoteUnion, true, false),
            vec!["get", "list", "set"]
        );
        assert!(complete("sensor ", CliCompletionTarget::Local, true, false).is_empty());

        let nodes = vec!["Alpha".into(), "Bravo".into(), "MyRepeater".into()];
        let vars = vec!["WiFi_SSID".into(), "gps".into(), "name".into()];
        assert_eq!(
            cli_completions(
                "login a",
                CliCompletionTarget::Local,
                true,
                false,
                &nodes,
                &[]
            ),
            vec!["Alpha"]
        );
        assert!(
            cli_completions(
                "login MyRepeater ",
                CliCompletionTarget::Local,
                true,
                false,
                &nodes,
                &[]
            )
            .is_empty()
        );
        assert_eq!(
            cli_completions(
                "get wifi",
                CliCompletionTarget::Local,
                true,
                false,
                &[],
                &vars
            ),
            vec!["WiFi_SSID"]
        );
        assert_eq!(
            cli_completions(
                "get name",
                CliCompletionTarget::Local,
                true,
                false,
                &[],
                &vars
            ),
            vec!["name"]
        );
        let local_radio_get =
            cli_completions("get ", CliCompletionTarget::Local, true, true, &[], &vars);
        assert!(local_radio_get.contains(&"custom".to_owned()));
        assert!(local_radio_get.contains(&"cad".to_owned()));
        assert!(local_radio_get.contains(&"wifi.status".to_owned()));
        assert!(!local_radio_get.contains(&"wifi.clear".to_owned()));
        assert!(!local_radio_get.contains(&"pin".to_owned()));

        let local_radio_set =
            cli_completions("set ", CliCompletionTarget::Local, true, true, &[], &vars);
        assert!(!local_radio_set.contains(&"custom".to_owned()));
        assert!(!local_radio_set.contains(&"bat".to_owned()));
        assert!(!local_radio_set.contains(&"public.key".to_owned()));
        assert!(!local_radio_set.contains(&"wifi.status".to_owned()));
        assert!(local_radio_set.contains(&"wifi.clear".to_owned()));
        assert!(local_radio_set.contains(&"pin".to_owned()));
        assert!(local_radio_set.contains(&"fan.lo".to_owned()));
    }

    #[test]
    fn apply_completion_spaces_arguments_and_keeps_completed_radio_cli_tight() {
        assert_eq!(
            cli_apply_completion("gps", "g", CliCompletionTarget::Local, true),
            "gps"
        );
        assert_eq!(
            cli_apply_completion("guard", "gps ", CliCompletionTarget::Local, true),
            "gps guard"
        );
        assert_eq!(
            cli_apply_completion("ble.name", "set ", CliCompletionTarget::Local, true),
            "set ble.name "
        );
        assert_eq!(
            cli_apply_completion("wifi.clear", "set ", CliCompletionTarget::Local, true),
            "set wifi.clear"
        );
        assert_eq!(
            cli_apply_completion("wifi.status", "get ", CliCompletionTarget::Local, true),
            "get wifi.status"
        );
        assert_eq!(
            cli_apply_completion("get", "g", CliCompletionTarget::RemoteRadio, false),
            "get "
        );
        assert_eq!(
            cli_apply_completion("set", "s", CliCompletionTarget::RemoteRadio, false),
            "set "
        );
        assert_eq!(
            cli_apply_completion("reboot", "r", CliCompletionTarget::RemoteRadio, false),
            "reboot"
        );
        assert_eq!(
            cli_apply_completion("help", "h", CliCompletionTarget::RemoteRadio, false),
            "help "
        );
        assert_eq!(
            cli_apply_completion("ver", "v", CliCompletionTarget::RemoteRepeater, false),
            "ver "
        );
        assert_eq!(
            cli_apply_completion("name", "set ", CliCompletionTarget::Local, false),
            "set name "
        );
    }

    #[test]
    fn radio_cli_passthrough_forwards_gps_without_allowing_unknown_verbs() {
        assert!(cli_should_send_radio_cli("gps", false));
        assert!(cli_should_send_radio_cli("GPS fix", false));
        for subcommand in COMMON_GPS_SUBCOMMANDS {
            let line = format!("gps {subcommand}");
            assert!(
                cli_should_send_radio_cli(&line, false),
                "expected {line} to pass through when allow_unmapped_verbs=false"
            );
        }
        assert!(!cli_should_send_radio_cli("blarg", false));
        assert!(cli_should_send_radio_cli("blarg", true));
        assert!(!cli_should_send_radio_cli("clock", true));
    }

    #[test]
    fn remote_set_completions_exclude_read_only_keys_while_get_retains_readable_ones() {
        const READ_ONLY_KEYS: &[&str] = &[
            "acl",
            "public.key",
            "role",
            "bridge.type",
            "bootloader.ver",
            "pwrmgt.support",
            "pwrmgt.source",
            "pwrmgt.bootreason",
            "pwrmgt.bootmv",
        ];

        for target in [
            CliCompletionTarget::RemoteRepeater,
            CliCompletionTarget::RemoteRoom,
            CliCompletionTarget::RemoteUnion,
        ] {
            let set_keys = complete("set ", target, true, false);
            assert!(set_keys.contains(&"name".to_owned()));
            assert!(set_keys.contains(&"cad".to_owned()));
            assert!(!set_keys.contains(&"freq".to_owned()));
            for key in READ_ONLY_KEYS {
                assert!(
                    !set_keys.contains(&(*key).to_owned()),
                    "set completions for {target:?} must exclude read-only key {key}"
                );
            }

            let get_keys = complete("get ", target, true, false);
            assert!(!get_keys.contains(&"acl".to_owned()));
            assert!(!get_keys.contains(&"prv.key".to_owned()));
            for key in &READ_ONLY_KEYS[1..] {
                assert!(
                    get_keys.contains(&(*key).to_owned()),
                    "get completions for {target:?} must retain readable key {key}"
                );
            }

            let region_subs = complete("region ", target, true, false);
            assert!(!region_subs.contains(&"load".to_owned()));
            assert!(region_subs.contains(&"list".to_owned()));
        }
    }
}
