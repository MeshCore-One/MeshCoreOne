use alloc::{borrow::ToOwned, string::String};

const ECHO_PREFIX_LEN: usize = 3;
const ECHO_SEPARATOR: u8 = b'|';
pub const MIN_PREFIXED_CLI_BYTES: usize = 5;

#[derive(Debug, Clone, PartialEq)]
pub enum CliResponse {
    Ok,
    Error(String),
    UnknownCommand(String),
    Version(String),
    DeviceTime(String),
    Name(String),
    Radio {
        frequency: f64,
        bandwidth: f64,
        spreading_factor: i32,
        coding_rate: i32,
    },
    TxPower(i32),
    RepeatMode(bool),
    AdvertInterval(i32),
    FloodAdvertInterval(i32),
    FloodMax(i32),
    Latitude(f64),
    Longitude(f64),
    OwnerInfo(String),
    Raw(String),
}

impl CliResponse {
    pub fn parse(text: &str, query: Option<&str>) -> Self {
        let raw_trimmed = text.trim();
        let prompt_value = strip_prompt_prefix(raw_trimmed);
        if prompt_value.is_none() {
            let status = raw_trimmed
                .strip_prefix('(')
                .and_then(|s| s.strip_suffix(')'))
                .map(str::trim)
                .filter(|inner| {
                    is_ok_response(inner)
                        || is_unknown_command_response(inner)
                        || is_error_response(inner)
                })
                .unwrap_or(raw_trimmed);

            if is_ok_response(status) {
                return Self::Ok;
            }
            if is_unknown_command_response(status) {
                return Self::UnknownCommand(status.to_owned());
            }
            if is_error_response(status) {
                return Self::Error(status.to_owned());
            }
            if raw_trimmed.starts_with("MeshCore v")
                || (raw_trimmed.starts_with('v') && raw_trimmed.contains('('))
                || query == Some("ver")
            {
                return Self::Version(raw_trimmed.to_owned());
            }
        }

        let value = prompt_value.unwrap_or(raw_trimmed);
        let parsed = match query {
            Some("get name") => Some(Self::Name(value.to_owned())),
            Some("get owner.info") => Some(Self::OwnerInfo(value.to_owned())),
            Some("clock")
                if value.contains("UTC") || (value.contains(':') && value.contains('/')) =>
            {
                Some(Self::DeviceTime(value.to_owned()))
            }
            Some("get radio") => parse_radio_csv(value),
            Some("get tx") => value.parse::<i32>().ok().map(Self::TxPower),
            Some("get repeat") if value.eq_ignore_ascii_case("on") => Some(Self::RepeatMode(true)),
            Some("get repeat") if value.eq_ignore_ascii_case("off") => {
                Some(Self::RepeatMode(false))
            }
            Some("get advert.interval") => value.parse().ok().map(Self::AdvertInterval),
            Some("get flood.advert.interval") => value.parse().ok().map(Self::FloodAdvertInterval),
            Some("get flood.max") => value.parse().ok().map(Self::FloodMax),
            Some("get lat") => parse_finite(value).map(Self::Latitude),
            Some("get lon") => parse_finite(value).map(Self::Longitude),
            _ => None,
        };
        parsed.unwrap_or_else(|| Self::Raw(value.to_owned()))
    }
}

fn is_structured_get_query(query: &str) -> bool {
    matches!(
        query,
        "get name"
            | "get owner.info"
            | "get radio"
            | "get tx"
            | "get repeat"
            | "get advert.interval"
            | "get flood.advert.interval"
            | "get flood.max"
            | "get lat"
            | "get lon"
            | "clock"
            | "ver"
    )
}

const READ_ONLY_COMMANDS: &[&str] = &[
    "ver",
    "clock",
    "board",
    "power",
    "neighbors",
    "powersaving",
    "region",
    "region home",
    "region default",
    "sensor list",
    "io",
    "stats-core",
    "stats-radio",
    "stats-packets",
    "gps",
    "gps fix",
    "gps period",
    "gps firstfix",
    "gps fix_stats",
    "gps guard",
    "gps fence",
    "gps ref",
    "gps diag",
    "gps advert",
];

pub fn is_read_only_query(command: &str) -> bool {
    let t = command.trim();
    READ_ONLY_COMMANDS.contains(&t)
        || t.strip_prefix("get ")
            .is_some_and(|rest| !rest.trim().is_empty())
        || t.strip_prefix("region get ")
            .is_some_and(|rest| !rest.trim().is_empty())
        || t.strip_prefix("region list ")
            .is_some_and(|rest| matches!(rest.trim(), "allowed" | "denied"))
        || t.strip_prefix("sensor list ")
            .is_some_and(|rest| rest.trim().parse::<i64>().is_ok())
        || t.strip_prefix("sensor get ")
            .is_some_and(|rest| !rest.trim().is_empty())
}

pub fn is_plausible_response(response: &str, query: &str) -> bool {
    if !is_structured_get_query(query) {
        return true;
    }
    match CliResponse::parse(response, Some(query)) {
        CliResponse::Raw(_) | CliResponse::Ok => false,
        CliResponse::Version(_) => query == "ver",
        _ => true,
    }
}

pub fn strip_leading_cli_spaces(command: &str) -> &str {
    command.trim_start_matches(' ')
}

pub fn split_echoed_prefix(text: &str) -> Option<(&str, &str)> {
    let bytes = text.as_bytes();
    if bytes.len() >= ECHO_PREFIX_LEN
        && bytes[0].is_ascii_hexdigit()
        && bytes[1].is_ascii_hexdigit()
        && bytes[2] == ECHO_SEPARATOR
    {
        return Some((&text[..ECHO_PREFIX_LEN], &text[ECHO_PREFIX_LEN..]));
    }
    None
}

pub fn split_cli_wire_prefix(command: &str) -> (Option<&str>, &str) {
    let trimmed = strip_leading_cli_spaces(command);
    let bytes = trimmed.as_bytes();
    if bytes.len() >= MIN_PREFIXED_CLI_BYTES && bytes[2] == ECHO_SEPARATOR {
        return (
            Some(&trimmed[..ECHO_PREFIX_LEN]),
            &trimmed[ECHO_PREFIX_LEN..],
        );
    }
    (None, trimmed)
}

pub fn split_cli_hex_prefix(command: &str) -> (Option<&str>, &str) {
    let trimmed = strip_leading_cli_spaces(command);
    if trimmed.len() >= MIN_PREFIXED_CLI_BYTES
        && let Some((prefix, body)) = split_echoed_prefix(trimmed)
    {
        return (Some(prefix), body);
    }
    (None, trimmed)
}

pub fn cli_wire_prefix(command: &str) -> Option<[u8; 3]> {
    split_cli_wire_prefix(command).0.map(|prefix| {
        let b = prefix.as_bytes();
        [b[0], b[1], b[2]]
    })
}

pub fn strip_prompt_prefix(text: &str) -> Option<&str> {
    if let Some(rest) = text.strip_prefix("> ") {
        Some(rest)
    } else if text == ">" {
        Some("")
    } else {
        None
    }
}

pub fn strip_cli_prompt(text: &str) -> &str {
    let trimmed = text.trim();
    strip_prompt_prefix(trimmed).unwrap_or(trimmed)
}

pub fn strip_cli_error_prefix(message: &str) -> &str {
    let trimmed = message.trim();
    for prefix in [
        "err: ", "err:", "err - ", "err ", "error: ", "error, ", "error ",
    ] {
        if let Some(head) = trimmed.get(..prefix.len())
            && head.eq_ignore_ascii_case(prefix)
        {
            return trimmed[prefix.len()..].trim_start();
        }
    }
    trimmed
}

fn is_ok_response(trimmed: &str) -> bool {
    trimmed.eq_ignore_ascii_case("ok")
        || trimmed.starts_with("OK - ")
        || trimmed.starts_with("OK, ")
}

fn is_unknown_command_response(trimmed: &str) -> bool {
    trimmed.eq_ignore_ascii_case("unknown command")
        || trimmed.starts_with("??:")
        || trimmed
            .get(..15)
            .is_some_and(|prefix| prefix.eq_ignore_ascii_case("unknown config:"))
        || (is_error_response(trimmed)
            && contains_ascii_case_insensitive(trimmed, "unknown command"))
}

fn is_error_response(trimmed: &str) -> bool {
    trimmed
        .get(..5)
        .is_some_and(|prefix| prefix.eq_ignore_ascii_case("error"))
        || trimmed.get(..4).is_some_and(|prefix| {
            prefix.eq_ignore_ascii_case("err ") || prefix.eq_ignore_ascii_case("err:")
        })
}

pub fn contains_ascii_case_insensitive(haystack: &str, needle: &str) -> bool {
    let h = haystack.as_bytes();
    let n = needle.as_bytes();
    if n.is_empty() {
        return true;
    }
    h.windows(n.len())
        .any(|window| window.eq_ignore_ascii_case(n))
}

fn parse_finite(s: &str) -> Option<f64> {
    s.parse::<f64>().ok().filter(|v| v.is_finite())
}

fn parse_radio_csv(trimmed: &str) -> Option<CliResponse> {
    let mut parts = trimmed.split(',').map(str::trim);
    let radio = CliResponse::Radio {
        frequency: parse_finite(parts.next()?)?,
        bandwidth: parse_finite(parts.next()?)?,
        spreading_factor: parts.next()?.parse().ok()?,
        coding_rate: parts.next()?.parse().ok()?,
    };
    parts.next().is_none().then_some(radio)
}
