use crate::error::OpError;
use crate::types::SecretString;
use mc1_store::store::rooms::{
    REMOTE_NODE_ROLE_ROOM_SERVER, ROOM_PERMISSION_ADMIN, ROOM_PERMISSION_GUEST,
    ROOM_PERMISSION_READ_WRITE,
};
use meshcore::protocol_limits::{
    MAX_DEFAULT_FLOOD_SCOPE_NAME_BYTES, MAX_DIRECT_MESSAGE_LENGTH, MAX_REMOTE_PASSWORD_BYTES,
    MAX_USABLE_NAME_BYTES,
};
use meshcore::{
    CliResponse, ContactFlags, OtherParamsConfig, PERM_ACL_ADMIN, PERM_ACL_READ_WRITE,
    PERM_ACL_ROLE_MASK,
};

use std::collections::{BTreeMap, BTreeSet};

const CLI_IGNORED_SPACE: u8 = 0x20;
const CLOCK_SYNC_COMMAND: &str = "clock sync";
const TIME_COMMAND_PREFIX: &str = "time ";
const PASSWORD_CHANGED_PREFIX: &str = "password now:";
const EMPTY_SENSOR_LIST_RESPONSE: &str = "no custom var";
const SENSOR_LIST_COUNT_SUFFIX: &str = " vars";
const SENSOR_NEXT_PAGE_PREFIX: &str = "... next:";
const SENSOR_ACCEPTED_SET_RESPONSE: &str = "ok";
const SENSOR_REJECTED_SET_RESPONSE: &str = "can't find custom var";
const SENSOR_MISSING_GET_RESPONSE: &str = "null";
const SENSOR_SET_PREFIX: &str = "sensor set ";
const CLOCK_AHEAD_ERROR_FRAGMENT: &str = "clock cannot go backwards";
const DEFAULT_SCOPE_SET_REPLY_MARKER: &str = "default scope is now";
const CLI_CORRELATION_PREFIX_BYTES: usize = 3;
const CLI_REPLY_MAX_BYTES: usize = 160;
const SENSOR_NEXT_RESERVE_BYTES: usize = 16;
const NUL_BYTE_LEN: usize = 1;
pub const SENSOR_TRUNCATED_BODY_PREFIX_BYTES: usize =
    CLI_REPLY_MAX_BYTES - SENSOR_NEXT_RESERVE_BYTES - NUL_BYTE_LEN;
const _: () = assert!(SENSOR_TRUNCATED_BODY_PREFIX_BYTES == 143);
pub const SENSOR_MAX_COMMAND_BYTES: usize =
    MAX_DIRECT_MESSAGE_LENGTH - CLI_CORRELATION_PREFIX_BYTES;
const _: () = assert!(SENSOR_MAX_COMMAND_BYTES == 157);
pub const MAX_SENSOR_SETTINGS_PAGES: u32 = 64;
pub const REGION_FETCH_CLI_TIMEOUT_MS: u64 = 10_000;
pub const TELEMETRY_AUDIENCE_CONTACTS: u8 = 1;

pub const FIRMWARE_REGION_DUMP_MAX_PAYLOAD_BYTES: usize = CLI_REPLY_MAX_BYTES - NUL_BYTE_LEN;
const _: () = assert!(FIRMWARE_REGION_DUMP_MAX_PAYLOAD_BYTES == 159);
pub const MAX_REGION_ENTRIES: usize = 32;
pub const MAX_REGION_NAME_BYTES: usize = MAX_DEFAULT_FLOOD_SCOPE_NAME_BYTES;
pub const FIRMWARE_REGION_NULL_TOKEN: &str = "<null>";
pub const UNSCOPED_REGION_NAME: &str = "*";
const DEFAULT_SCOPE_REPLY_MARKER: &str = "default scope is";

pub const OWNER_INFO_MAX_LENGTH: u32 = 119;
pub const ADVERT_INTERVAL_MIN_MINUTES: u32 = 60;
pub const ADVERT_INTERVAL_MAX_MINUTES: u32 = 240;
pub const FLOOD_INTERVAL_MIN_HOURS: u32 = 3;
pub const FLOOD_INTERVAL_MAX_HOURS: u32 = 168;
pub const FLOOD_MAX_HOPS_MIN: u32 = 0;
pub const FLOOD_MAX_HOPS_MAX: u32 = 64;

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct RepeaterRegionEntry {
    pub name: String,
    pub parent_name: Option<String>,
    pub depth: u32,
    pub flood_allowed: bool,
    pub is_home: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum ParsedDefaultScope {
    Cleared,
    Named { name: String },
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct RemoteClockReading {
    pub formatted_utc: String,
    pub utc_epoch_seconds: i64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum ClockSyncOutcome {
    Synced { clock: Option<RemoteClockReading> },
    ClockAhead,
    Failed { message: String },
    Unexpected { response: String },
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum RemoteAdvertOutcome {
    Sent,
    Failed { message: String },
    Unexpected { response: String },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct RegionMutationOutcome {
    pub saved_to_flash: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum RegionRemoveOutcome {
    Removed { saved_to_flash: bool },
    NotEmpty,
    UnknownRegion,
    Failed,
}

#[derive(Debug, Clone, Copy, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct RemoteNodeSettingsLimits {
    pub owner_info_max_length: u32,
    pub advert_interval_min_minutes: u32,
    pub advert_interval_max_minutes: u32,
    pub flood_interval_min_hours: u32,
    pub flood_interval_max_hours: u32,
    pub flood_max_hops_min: u32,
    pub flood_max_hops_max: u32,
    pub max_node_name_bytes: u32,
    pub max_region_name_bytes: u32,
    pub firmware_region_dump_max_payload_bytes: u32,
    pub latitude_min: f64,
    pub latitude_max: f64,
    pub longitude_min: f64,
    pub longitude_max: f64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct RemoteBehaviorValidation {
    pub advert_interval_invalid: bool,
    pub flood_interval_invalid: bool,
    pub flood_max_hops_invalid: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct RemoteIdentityValidation {
    pub name_too_long: bool,
    pub latitude_out_of_range: bool,
    pub longitude_out_of_range: bool,
}

pub const fn remote_node_settings_limits() -> RemoteNodeSettingsLimits {
    RemoteNodeSettingsLimits {
        owner_info_max_length: OWNER_INFO_MAX_LENGTH,
        advert_interval_min_minutes: ADVERT_INTERVAL_MIN_MINUTES,
        advert_interval_max_minutes: ADVERT_INTERVAL_MAX_MINUTES,
        flood_interval_min_hours: FLOOD_INTERVAL_MIN_HOURS,
        flood_interval_max_hours: FLOOD_INTERVAL_MAX_HOURS,
        flood_max_hops_min: FLOOD_MAX_HOPS_MIN,
        flood_max_hops_max: FLOOD_MAX_HOPS_MAX,
        max_node_name_bytes: MAX_USABLE_NAME_BYTES as u32,
        max_region_name_bytes: MAX_REGION_NAME_BYTES as u32,
        firmware_region_dump_max_payload_bytes: FIRMWARE_REGION_DUMP_MAX_PAYLOAD_BYTES as u32,
        latitude_min: crate::settings::LATITUDE_MIN_DEG,
        latitude_max: crate::settings::LATITUDE_MAX_DEG,
        longitude_min: crate::settings::LONGITUDE_MIN_DEG,
        longitude_max: crate::settings::LONGITUDE_MAX_DEG,
    }
}

pub fn validate_remote_behavior_fields(
    advert_interval_minutes: Option<i32>,
    flood_interval_hours: Option<i32>,
    flood_max_hops: Option<i32>,
) -> RemoteBehaviorValidation {
    let advert_interval_invalid = advert_interval_minutes.is_some_and(|v| {
        v != 0
            && !(ADVERT_INTERVAL_MIN_MINUTES as i32..=ADVERT_INTERVAL_MAX_MINUTES as i32)
                .contains(&v)
    });
    let flood_interval_invalid = flood_interval_hours.is_some_and(|v| {
        v != 0 && !(FLOOD_INTERVAL_MIN_HOURS as i32..=FLOOD_INTERVAL_MAX_HOURS as i32).contains(&v)
    });
    let flood_max_hops_invalid = flood_max_hops
        .is_some_and(|v| !(FLOOD_MAX_HOPS_MIN as i32..=FLOOD_MAX_HOPS_MAX as i32).contains(&v));
    RemoteBehaviorValidation {
        advert_interval_invalid,
        flood_interval_invalid,
        flood_max_hops_invalid,
    }
}

pub fn validate_remote_identity_fields(
    name: Option<&str>,
    latitude: Option<f64>,
    longitude: Option<f64>,
) -> RemoteIdentityValidation {
    let name_too_long = name.is_some_and(|n| n.len() > MAX_USABLE_NAME_BYTES);
    let latitude_out_of_range = latitude.is_some_and(|lat| {
        !lat.is_finite()
            || !(crate::settings::LATITUDE_MIN_DEG..=crate::settings::LATITUDE_MAX_DEG)
                .contains(&lat)
    });
    let longitude_out_of_range = longitude.is_some_and(|lon| {
        !lon.is_finite()
            || !(crate::settings::LONGITUDE_MIN_DEG..=crate::settings::LONGITUDE_MAX_DEG)
                .contains(&lon)
    });
    RemoteIdentityValidation {
        name_too_long,
        latitude_out_of_range,
        longitude_out_of_range,
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct ParsedRegionTree {
    pub entries: Vec<RepeaterRegionEntry>,
    pub truncated: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct ParsedRegionGetEntry {
    pub name: String,
    pub parent_name: Option<String>,
    pub flood_allowed: bool,
}

pub(crate) fn strip_region_hash(name: &str) -> &str {
    name.strip_prefix('#').unwrap_or(name)
}

pub(crate) fn region_names_match(a: &str, b: &str) -> bool {
    strip_region_hash(a) == strip_region_hash(b)
}

fn parse_region_tree_lines(response: &str) -> Vec<RepeaterRegionEntry> {
    let mut entries = Vec::new();
    let mut stack: Vec<String> = Vec::new();
    for raw_line in response.split('\n') {
        let line = raw_line.strip_suffix('\r').unwrap_or(raw_line);
        if line.is_empty() {
            continue;
        }
        let depth = line.bytes().take_while(|&b| b == b' ').count();
        let rest = &line[depth..];
        if rest.is_empty() {
            return Vec::new();
        }
        let (after_flood, flood_allowed) = match rest.strip_suffix(" F") {
            Some(prefix) => (prefix, true),
            None => (rest, false),
        };
        let (name, is_home) = match after_flood.strip_suffix('^') {
            Some(prefix) => (prefix, true),
            None => (after_flood, false),
        };
        if name.is_empty() || name.contains(' ') || depth > stack.len() {
            return Vec::new();
        }
        stack.truncate(depth);
        stack.push(name.to_owned());
        let parent_name = (depth > 0).then(|| stack[depth - 1].clone());
        entries.push(RepeaterRegionEntry {
            name: name.to_owned(),
            parent_name,
            depth: depth as u32,
            flood_allowed,
            is_home,
        });
    }
    entries
}

pub fn parse_region_tree(response: &str) -> Vec<RepeaterRegionEntry> {
    if response.len() >= FIRMWARE_REGION_DUMP_MAX_PAYLOAD_BYTES || !response.ends_with('\n') {
        return Vec::new();
    }
    parse_region_tree_lines(response)
}

pub(crate) fn parse_region_tree_prefix(response: &str) -> Option<ParsedRegionTree> {
    let truncated =
        response.len() >= FIRMWARE_REGION_DUMP_MAX_PAYLOAD_BYTES || !response.ends_with('\n');
    if !truncated {
        let entries = parse_region_tree_lines(response);
        return (!entries.is_empty()).then_some(ParsedRegionTree {
            entries,
            truncated: false,
        });
    }
    let safe_prefix = response.rfind('\n').map(|idx| &response[..=idx])?;
    let entries = parse_region_tree_lines(safe_prefix);
    (!entries.is_empty()).then_some(ParsedRegionTree {
        entries,
        truncated: true,
    })
}

pub(crate) fn parse_region_name_list_reply(response: &str) -> Result<Vec<String>, OpError> {
    let trimmed = strip_cli_prompt(response).trim();
    if trimmed.is_empty() || trimmed.eq_ignore_ascii_case("-none-") {
        return Ok(Vec::new());
    }
    match CliResponse::parse(trimmed, None) {
        CliResponse::Error(msg) | CliResponse::UnknownCommand(msg) => {
            return Err(OpError::RadioCliRejected(
                strip_cli_error_prefix(&msg).to_owned(),
            ));
        }
        _ => {}
    }
    if trimmed
        .get(..3)
        .is_some_and(|p| p.eq_ignore_ascii_case("err"))
    {
        return Err(OpError::RadioCliRejected(
            strip_cli_error_prefix(trimmed).to_owned(),
        ));
    }
    let mut names = Vec::new();
    for raw in trimmed.split(',') {
        let name = raw.trim();
        if !name.is_empty() {
            names.push(strip_region_hash(name).to_owned());
        }
    }
    Ok(names)
}

pub(crate) fn parse_region_get_reply(response: &str) -> Option<ParsedRegionGetEntry> {
    let trimmed = strip_cli_prompt(response).trim();
    if trimmed.is_empty()
        || trimmed
            .get(..3)
            .is_some_and(|p| p.eq_ignore_ascii_case("err"))
    {
        return None;
    }
    let mut tokens: Vec<&str> = trimmed.split_ascii_whitespace().collect();
    if tokens.is_empty() {
        return None;
    }
    let flood_allowed = if tokens.last().copied() == Some("F") {
        tokens.pop();
        true
    } else {
        false
    };
    match tokens.as_slice() {
        [raw_name] => {
            let name = strip_region_hash(raw_name);
            if name.is_empty() {
                return None;
            }
            let parent_name =
                (name != UNSCOPED_REGION_NAME).then(|| UNSCOPED_REGION_NAME.to_owned());
            Some(ParsedRegionGetEntry {
                name: name.to_owned(),
                parent_name,
                flood_allowed,
            })
        }
        [raw_name, raw_parent]
            if raw_parent.starts_with('(') && raw_parent.ends_with(')') && raw_parent.len() > 2 =>
        {
            let name = strip_region_hash(raw_name);
            let parent = strip_region_hash(&raw_parent[1..raw_parent.len() - 1]);
            if name.is_empty() || parent.is_empty() {
                return None;
            }
            Some(ParsedRegionGetEntry {
                name: name.to_owned(),
                parent_name: Some(parent.to_owned()),
                flood_allowed,
            })
        }
        _ => None,
    }
}

pub(crate) fn parse_region_home_reply(response: &str) -> Option<String> {
    let trimmed = strip_cli_prompt(response).trim();
    let lower = trimmed.to_ascii_lowercase();
    let idx = lower.find("home is ")?;
    let name = strip_region_hash(trimmed[idx + "home is ".len()..].trim());
    (!name.is_empty()).then(|| name.to_owned())
}

pub(crate) fn reconstruct_region_tree(
    entries: Vec<RepeaterRegionEntry>,
    home_name: Option<&str>,
) -> Vec<RepeaterRegionEntry> {
    let mut by_name: BTreeMap<String, RepeaterRegionEntry> = BTreeMap::new();
    let mut insertion_order: Vec<String> = Vec::new();
    for mut entry in entries {
        let key = strip_region_hash(&entry.name).to_owned();
        entry.name = key.clone();
        if let Some(parent) = entry.parent_name.as_mut() {
            *parent = strip_region_hash(parent).to_owned();
        }
        if let Some(home) = home_name
            && region_names_match(&key, home)
        {
            entry.is_home = true;
        }
        match by_name.entry(key) {
            std::collections::btree_map::Entry::Vacant(slot) => {
                insertion_order.push(slot.key().clone());
                slot.insert(entry);
            }
            std::collections::btree_map::Entry::Occupied(mut slot) => {
                if entry.is_home {
                    slot.get_mut().is_home = true;
                }
            }
        }
    }

    let mut children: BTreeMap<String, Vec<String>> = BTreeMap::new();
    for key in &insertion_order {
        if key == UNSCOPED_REGION_NAME {
            continue;
        }
        let parent_key = by_name
            .get(key)
            .and_then(|e| e.parent_name.as_deref())
            .filter(|p| *p != key && by_name.contains_key(*p))
            .unwrap_or(UNSCOPED_REGION_NAME)
            .to_owned();
        children.entry(parent_key).or_default().push(key.clone());
    }

    fn dfs(
        key: &str,
        parent: Option<&str>,
        depth: u32,
        by_name: &BTreeMap<String, RepeaterRegionEntry>,
        children: &BTreeMap<String, Vec<String>>,
        visited: &mut BTreeSet<String>,
        out: &mut Vec<RepeaterRegionEntry>,
    ) {
        if !visited.insert(key.to_owned()) {
            return;
        }
        if let Some(entry) = by_name.get(key) {
            out.push(RepeaterRegionEntry {
                name: entry.name.clone(),
                parent_name: parent.map(ToOwned::to_owned),
                depth,
                flood_allowed: entry.flood_allowed,
                is_home: entry.is_home,
            });
        }
        if let Some(kids) = children.get(key) {
            for kid in kids {
                dfs(kid, Some(key), depth + 1, by_name, children, visited, out);
            }
        }
    }

    let mut visited = BTreeSet::new();
    let mut out = Vec::with_capacity(by_name.len());
    if by_name.contains_key(UNSCOPED_REGION_NAME) {
        dfs(
            UNSCOPED_REGION_NAME,
            None,
            0,
            &by_name,
            &children,
            &mut visited,
            &mut out,
        );
    }
    for key in &insertion_order {
        if !visited.contains(key) {
            let fallback_parent = by_name
                .contains_key(UNSCOPED_REGION_NAME)
                .then_some(UNSCOPED_REGION_NAME);
            let depth = u32::from(fallback_parent.is_some());
            dfs(
                key,
                fallback_parent,
                depth,
                &by_name,
                &children,
                &mut visited,
                &mut out,
            );
        }
    }
    out
}

pub fn parse_default_scope_reply(response: &str) -> Option<ParsedDefaultScope> {
    let last = response.lines().map(str::trim).rfind(|l| !l.is_empty())?;
    let line = last.strip_prefix('>').map_or(last, str::trim);
    if !line
        .to_ascii_lowercase()
        .contains(DEFAULT_SCOPE_REPLY_MARKER)
    {
        return None;
    }
    let token = line.split(' ').rfind(|t| !t.is_empty())?;
    if token == FIRMWARE_REGION_NULL_TOKEN || token == UNSCOPED_REGION_NAME {
        Some(ParsedDefaultScope::Cleared)
    } else {
        Some(ParsedDefaultScope::Named {
            name: token.to_owned(),
        })
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct SensorSetting {
    pub key: String,
    pub value: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct SensorSettingsPage {
    pub total: u32,
    pub settings: Vec<SensorSetting>,
    pub next: Option<u32>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum NoReplyCommandKind {
    Reboot,
    PowerOff,
}

pub fn validate_remote_password_length(password: &str) -> Result<(), OpError> {
    if password.len() <= MAX_REMOTE_PASSWORD_BYTES {
        Ok(())
    } else {
        Err(OpError::InvalidPasswordLength)
    }
}

pub const fn resolve_permission_level(role: u8, is_admin: bool, acl_permissions: u8) -> u8 {
    if is_admin {
        return ROOM_PERMISSION_ADMIN;
    }
    match acl_permissions & PERM_ACL_ROLE_MASK {
        PERM_ACL_ADMIN => ROOM_PERMISSION_ADMIN,
        PERM_ACL_READ_WRITE if role == REMOTE_NODE_ROLE_ROOM_SERVER => ROOM_PERMISSION_READ_WRITE,
        _ => ROOM_PERMISSION_GUEST,
    }
}

pub fn strip_leading_cli_spaces(command: &str) -> &str {
    let bytes = command.as_bytes();
    let idx = bytes
        .iter()
        .position(|&b| b != CLI_IGNORED_SPACE)
        .unwrap_or(bytes.len());
    &command[idx..]
}

pub fn rewrite_remote_cli_command(command: &str, unix_secs: i64) -> String {
    let trimmed = strip_leading_cli_spaces(command);
    let normalized = trimmed
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
        .to_ascii_lowercase();
    if normalized == CLOCK_SYNC_COMMAND {
        let clamped = unix_secs.clamp(0, i64::from(u32::MAX)) as u32;
        return format!("{TIME_COMMAND_PREFIX}{clamped}");
    }
    trimmed.to_owned()
}

fn strip_optional_cli_prefix(command: &str) -> &str {
    let trimmed = strip_leading_cli_spaces(command);
    if trimmed.len() > 4 && trimmed.as_bytes()[2] == b'|' {
        &trimmed[3..]
    } else {
        trimmed
    }
}

pub fn is_remote_region_load_command(command: &str) -> bool {
    let body = strip_leading_cli_spaces(strip_optional_cli_prefix(command));
    let mut parts = body.split(' ').filter(|part| !part.is_empty());
    let (Some(head), Some(sub)) = (parts.next(), parts.next()) else {
        return false;
    };
    head.get(..6)
        .is_some_and(|prefix| prefix.eq_ignore_ascii_case("region"))
        && sub.eq_ignore_ascii_case("load")
}

pub fn classify_no_reply_command(command: &str) -> Option<NoReplyCommandKind> {
    let trimmed = strip_optional_cli_prefix(command);
    if trimmed.starts_with("reboot") || trimmed.starts_with("clkreboot") {
        Some(NoReplyCommandKind::Reboot)
    } else if trimmed.starts_with("poweroff") || trimmed.starts_with("shutdown") {
        Some(NoReplyCommandKind::PowerOff)
    } else {
        None
    }
}

pub fn is_admin_password_change_command(command: &str) -> bool {
    strip_leading_cli_spaces(command)
        .strip_prefix("password ")
        .is_some_and(|rest| !rest.trim().is_empty())
}

pub fn validate_sensor_command(command: &str) -> Result<(), OpError> {
    if command.is_empty()
        || command.len() > MAX_DIRECT_MESSAGE_LENGTH
        || command.chars().any(char::is_control)
    {
        return Err(OpError::InvalidSensorSetting);
    }
    Ok(())
}

pub fn is_password_change_successful(response: &str) -> bool {
    match CliResponse::parse(response, None) {
        CliResponse::Ok => true,
        CliResponse::Raw(text) => text.starts_with(PASSWORD_CHANGED_PREFIX),
        _ => false,
    }
}

pub fn parse_sensor_settings_page(
    response: &str,
    offset: u32,
) -> Result<SensorSettingsPage, OpError> {
    if response == EMPTY_SENSOR_LIST_RESPONSE && offset == 0 {
        return Ok(SensorSettingsPage {
            total: 0,
            settings: Vec::new(),
            next: None,
        });
    }
    let mut lines: Vec<&str> = response.split('\n').collect();
    if lines.last() == Some(&"") {
        lines.pop();
    }
    let header = lines.first().copied().ok_or(OpError::InvalidResponse)?;
    let total_str = header
        .strip_suffix(SENSOR_LIST_COUNT_SUFFIX)
        .ok_or(OpError::InvalidResponse)?;
    let total: u32 = total_str.parse().map_err(|_| OpError::InvalidResponse)?;
    if total == 0 || offset >= total {
        return Err(OpError::InvalidResponse);
    }
    let header_bytes = header.len();
    let mut body_lines = &mut lines[1..];
    let mut next: Option<u32> = None;
    if let Some(last) = body_lines.last().copied()
        && let Some(raw_next) = last.strip_prefix(SENSOR_NEXT_PAGE_PREFIX)
    {
        next = Some(raw_next.parse().map_err(|_| OpError::InvalidResponse)?);
        let new_len = body_lines.len() - 1;
        body_lines = &mut body_lines[..new_len];
    }
    if next.is_none()
        && body_lines.len() == 1
        && let Some(line) = body_lines.first_mut()
        && header_bytes + 1 + line.len() > SENSOR_TRUNCATED_BODY_PREFIX_BYTES
    {
        let split_at = SENSOR_TRUNCATED_BODY_PREFIX_BYTES.saturating_sub(header_bytes + 1);
        if split_at > 0
            && split_at < line.len()
            && let Some((head, tail)) = line.split_at_checked(split_at)
            && let Some(raw_next) = tail.strip_prefix(SENSOR_NEXT_PAGE_PREFIX)
        {
            next = Some(raw_next.parse().map_err(|_| OpError::InvalidResponse)?);
            *line = head;
        }
    }
    let mut keys = BTreeSet::new();
    let mut settings = Vec::with_capacity(body_lines.len());
    for &line in body_lines.iter() {
        if let Some((key, value)) = line.split_once('=') {
            if key.is_empty() || !keys.insert(key) {
                return Err(OpError::InvalidResponse);
            }
            settings.push(SensorSetting {
                key: key.to_owned(),
                value: value.to_owned(),
            });
        } else if body_lines.len() == 1
            && header_bytes + 1 + line.len() == SENSOR_TRUNCATED_BODY_PREFIX_BYTES
            && !line.is_empty()
        {
            settings.push(SensorSetting {
                key: line.to_owned(),
                value: String::new(),
            });
        } else {
            return Err(OpError::InvalidResponse);
        }
    }
    let count = u32::try_from(settings.len()).map_err(|_| OpError::InvalidResponse)?;
    let end = offset.checked_add(count).ok_or(OpError::InvalidResponse)?;
    if settings.is_empty() || end > total {
        return Err(OpError::InvalidResponse);
    }
    match next {
        Some(page_next) => {
            if page_next != end || page_next <= offset || page_next >= total {
                return Err(OpError::InvalidResponse);
            }
        }
        None if end != total => return Err(OpError::InvalidResponse),
        None => {}
    }
    Ok(SensorSettingsPage {
        total,
        settings,
        next,
    })
}

pub fn validate_sensor_setting_reply(response: &str) -> Result<(), OpError> {
    if response == SENSOR_ACCEPTED_SET_RESPONSE {
        Ok(())
    } else if response == SENSOR_REJECTED_SET_RESPONSE
        || matches!(CliResponse::parse(response, None), CliResponse::Error(_))
    {
        Err(OpError::SensorSettingRejected)
    } else {
        Err(OpError::InvalidResponse)
    }
}

pub fn strip_cli_prompt(text: &str) -> &str {
    let trimmed = text.trim();
    if let Some(rest) = trimmed.strip_prefix("> ") {
        rest
    } else if trimmed == ">" {
        ""
    } else {
        trimmed
    }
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

fn contains_ascii_case_insensitive(haystack: &str, needle: &str) -> bool {
    let h = haystack.as_bytes();
    let n = needle.as_bytes();
    if n.is_empty() {
        return true;
    }
    h.windows(n.len()).any(|w| w.eq_ignore_ascii_case(n))
}

fn is_leap_year(year: i64) -> bool {
    (year % 4 == 0 && year % 100 != 0) || year % 400 == 0
}

fn days_in_month(year: i64, month: u8) -> u8 {
    match month {
        1 | 3 | 5 | 7 | 8 | 10 | 12 => 31,
        4 | 6 | 9 | 11 => 30,
        2 if is_leap_year(year) => 29,
        2 => 28,
        _ => 0,
    }
}

fn days_from_civil(year: i64, month: u8, day: u8) -> i64 {
    let y = year - i64::from(month <= 2);
    let era = y.div_euclid(400);
    let yoe = y.rem_euclid(400);
    let m = i64::from(month);
    let d = i64::from(day);
    let doy = (153 * (m + if m > 2 { -3 } else { 9 }) + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146_097 + doe - 719_468
}

fn parse_ascii_digits(bytes: &[u8]) -> Option<u32> {
    if bytes.is_empty() || !bytes.iter().all(u8::is_ascii_digit) {
        return None;
    }
    std::str::from_utf8(bytes).ok()?.parse().ok()
}

fn parse_clock_at_separator(text: &str, sep_idx: usize) -> Option<RemoteClockReading> {
    let b = text.as_bytes();
    if sep_idx < 4 {
        return None;
    }
    let minute = parse_ascii_digits(&b[sep_idx - 2..sep_idx])?;
    if b[sep_idx - 3] != b':' {
        return None;
    }
    let colon = sep_idx - 3;
    let hour_start = if colon >= 2 && b[colon - 2].is_ascii_digit() {
        colon - 2
    } else {
        colon - 1
    };
    if hour_start > 0 && b[hour_start - 1].is_ascii_digit() {
        return None;
    }
    let hour = parse_ascii_digits(&b[hour_start..colon])?;
    if hour > 23 || minute > 59 {
        return None;
    }

    let date_start = sep_idx + 3;
    let rest = &b[date_start..];
    let slash1 = rest.iter().position(|&c| c == b'/')?;
    if !(1..=2).contains(&slash1) {
        return None;
    }
    let day = parse_ascii_digits(&rest[..slash1])?;
    let after_slash1 = &rest[slash1 + 1..];
    let slash2 = after_slash1.iter().position(|&c| c == b'/')?;
    if !(1..=2).contains(&slash2) {
        return None;
    }
    let month = parse_ascii_digits(&after_slash1[..slash2])?;
    let after_slash2 = &after_slash1[slash2 + 1..];
    if after_slash2.len() < 8 || &after_slash2[4..8] != b" UTC" {
        return None;
    }
    let year = parse_ascii_digits(&after_slash2[..4])?;
    if !(1970..=9999).contains(&year)
        || !(1..=12).contains(&month)
        || day == 0
        || day > u32::from(days_in_month(i64::from(year), month as u8))
    {
        return None;
    }
    let end = date_start + slash1 + 1 + slash2 + 1 + 8;
    let days = days_from_civil(i64::from(year), month as u8, day as u8);
    let utc_epoch_seconds = days * 86_400 + i64::from(hour) * 3_600 + i64::from(minute) * 60;
    Some(RemoteClockReading {
        formatted_utc: text[hour_start..end].to_owned(),
        utc_epoch_seconds,
    })
}

pub fn parse_remote_clock_reading(text: &str) -> Option<RemoteClockReading> {
    let mut search_from = 0;
    while let Some(rel) = text[search_from..].find(" - ") {
        let sep_idx = search_from + rel;
        if let Some(reading) = parse_clock_at_separator(text, sep_idx) {
            return Some(reading);
        }
        search_from = sep_idx + 3;
    }
    None
}

pub fn classify_clock_sync_response(response: &str) -> ClockSyncOutcome {
    match CliResponse::parse(response, None) {
        CliResponse::Ok => ClockSyncOutcome::Synced {
            clock: parse_remote_clock_reading(response),
        },
        CliResponse::Error(msg) => {
            if contains_ascii_case_insensitive(&msg, CLOCK_AHEAD_ERROR_FRAGMENT) {
                ClockSyncOutcome::ClockAhead
            } else {
                ClockSyncOutcome::Failed {
                    message: strip_cli_error_prefix(&msg).to_owned(),
                }
            }
        }
        _ => ClockSyncOutcome::Unexpected {
            response: response.to_owned(),
        },
    }
}

pub fn classify_remote_advert_response(response: &str) -> RemoteAdvertOutcome {
    match CliResponse::parse(response, None) {
        CliResponse::Ok => RemoteAdvertOutcome::Sent,
        CliResponse::Error(msg) => {
            let stripped = strip_cli_error_prefix(&msg);
            RemoteAdvertOutcome::Failed {
                message: if stripped.is_empty() {
                    msg
                } else {
                    stripped.to_owned()
                },
            }
        }
        CliResponse::UnknownCommand(msg) => RemoteAdvertOutcome::Failed { message: msg },
        _ => RemoteAdvertOutcome::Unexpected {
            response: response.to_owned(),
        },
    }
}

pub fn parse_room_guest_password_reply(response: &str) -> SecretString {
    match CliResponse::parse(response, Some("get guest.password")) {
        CliResponse::Ok | CliResponse::Error(_) | CliResponse::UnknownCommand(_) => {
            SecretString::new(String::new())
        }
        _ => SecretString::new(strip_cli_prompt(response).to_owned()),
    }
}

pub fn parse_room_allow_read_only_reply(response: &str) -> Result<bool, OpError> {
    match CliResponse::parse(response, Some("get allow.read.only")) {
        CliResponse::Raw(value) => {
            let trimmed = value.trim();
            if trimmed.eq_ignore_ascii_case("on") {
                Ok(true)
            } else if trimmed.eq_ignore_ascii_case("off") {
                Ok(false)
            } else {
                Err(OpError::InvalidResponse)
            }
        }
        CliResponse::Error(msg) | CliResponse::UnknownCommand(msg) => Err(
            OpError::RadioCliRejected(strip_cli_error_prefix(&msg).to_owned()),
        ),
        _ => Err(OpError::InvalidResponse),
    }
}

pub fn parse_sensor_get_value(response: &str) -> Result<Option<String>, OpError> {
    if response == SENSOR_MISSING_GET_RESPONSE {
        return Ok(None);
    }
    response
        .strip_prefix("> ")
        .map(|v| Some(v.to_owned()))
        .ok_or(OpError::InvalidResponse)
}

fn is_sensor_token(value: &str) -> bool {
    !value.is_empty() && !value.chars().any(|c| c.is_whitespace() || c.is_control())
}

pub fn format_sensor_set_command(key: &str, value: &str) -> Result<String, OpError> {
    if !is_sensor_token(key) || !is_sensor_token(value) {
        return Err(OpError::InvalidSensorSetting);
    }
    let command = format!("{SENSOR_SET_PREFIX}{key} {value}");
    if command.len() > SENSOR_MAX_COMMAND_BYTES {
        return Err(OpError::InvalidSensorSetting);
    }
    validate_sensor_command(&command)?;
    Ok(command)
}

fn is_region_name_byte(b: u8) -> bool {
    matches!(b, b'-' | b'$' | b'#' | b'0'..=b'9') || b >= b'A'
}

pub fn validate_region_token(name: &str, max_bytes: Option<usize>) -> Result<&str, OpError> {
    if name.is_empty()
        || !name.bytes().all(is_region_name_byte)
        || name.chars().any(|c| c.is_whitespace() || c.is_control())
        || max_bytes.is_some_and(|max| name.len() > max)
    {
        return Err(OpError::InvalidInput);
    }
    Ok(name)
}

pub fn is_default_scope_set_reply(response: &str) -> bool {
    contains_ascii_case_insensitive(response, DEFAULT_SCOPE_SET_REPLY_MARKER)
}

pub fn display_owner_info(wire: &str) -> String {
    wire.replace("\r\n", "\n").replace(['\r', '|'], "\n")
}

pub fn wire_owner_info(display: &str) -> String {
    display.replace("\r\n", "|").replace(['\r', '\n'], "|")
}

pub const fn contact_needs_telemetry_base_grant(
    flags: u8,
    other_params: &OtherParamsConfig,
) -> bool {
    if other_params.telemetry_mode_base != TELEMETRY_AUDIENCE_CONTACTS {
        return false;
    }
    if (flags & ContactFlags::TELEMETRY_BASE.0) != 0 {
        return false;
    }
    let needs_location = other_params.telemetry_mode_location == TELEMETRY_AUDIENCE_CONTACTS
        && (flags & ContactFlags::TELEMETRY_LOCATION.0) != 0;
    let needs_environment = other_params.telemetry_mode_environment == TELEMETRY_AUDIENCE_CONTACTS
        && (flags & ContactFlags::TELEMETRY_ENVIRONMENT.0) != 0;
    needs_location || needs_environment
}

#[cfg(test)]
mod tests {
    use super::*;
    use mc1_store::store::rooms::REMOTE_NODE_ROLE_REPEATER as REP;
    use mc1_store::store::rooms::REMOTE_NODE_ROLE_ROOM_SERVER as ROOM;
    use mc1_store::store::rooms::REMOTE_NODE_ROLE_SENSOR as SENS;
    use mc1_store::store::rooms::{
        ROOM_PERMISSION_ADMIN as ADM, ROOM_PERMISSION_GUEST as GST,
        ROOM_PERMISSION_READ_WRITE as RW,
    };
    use meshcore::{
        InboundPacket, PERM_ACL_ADMIN, PERM_ACL_GUEST, PERM_ACL_READ_ONLY, PERM_ACL_READ_WRITE,
        ResponseCode, parse_packet,
    };

    #[test]
    fn resolve_permission_level_maps_firmware_acl_roles_to_room_permission_domain() {
        for (role, adm, acl, expected) in [
            (ROOM, false, PERM_ACL_GUEST, GST),
            (ROOM, false, PERM_ACL_READ_ONLY, GST),
            (ROOM, false, PERM_ACL_READ_WRITE, RW),
            (ROOM, false, PERM_ACL_ADMIN, ADM),
            (ROOM, true, PERM_ACL_GUEST, ADM),
            (ROOM, false, 0xC3, ADM),
            (REP, false, PERM_ACL_ADMIN, ADM),
            (REP, false, PERM_ACL_READ_ONLY, GST),
            (REP, false, PERM_ACL_READ_WRITE, GST),
            (REP, false, PERM_ACL_GUEST, GST),
            (SENS, true, 0xC3, ADM),
            (SENS, false, 0xC3, ADM),
            (SENS, false, 0xC1, GST),
            (SENS, false, PERM_ACL_READ_ONLY, GST),
            (SENS, false, PERM_ACL_READ_WRITE, GST),
            (SENS, false, PERM_ACL_GUEST, GST),
        ] {
            assert_eq!(resolve_permission_level(role, adm, acl), expected);
        }
        for (ind, role, expected) in [
            (1u8, ROOM, ADM),
            (0, ROOM, RW),
            (2, ROOM, GST),
            (1, REP, ADM),
            (0, REP, GST),
            (1, SENS, ADM),
            (0, SENS, GST),
        ] {
            let pkt = [ResponseCode::LoginSuccess.as_byte(), ind, 1, 2, 3, 4, 5, 6];
            let InboundPacket::LoginSuccess(info) = parse_packet(&pkt).unwrap() else {
                panic!()
            };
            assert_eq!(
                resolve_permission_level(role, info.is_admin(), info.permissions),
                expected
            );
        }
    }

    #[test]
    fn cli_classifiers_match_firmware_case_sensitivity_and_sensor_clock_sync() {
        for (cmd, want) in [
            ("reboot", Some(NoReplyCommandKind::Reboot)),
            ("  clkreboot now ", Some(NoReplyCommandKind::Reboot)),
            ("  poweroff", Some(NoReplyCommandKind::PowerOff)),
            ("shutdown now", Some(NoReplyCommandKind::PowerOff)),
            ("rebootx", Some(NoReplyCommandKind::Reboot)),
            ("poweroffx", Some(NoReplyCommandKind::PowerOff)),
            ("01|reboot", Some(NoReplyCommandKind::Reboot)),
            ("REBOOT", None),
            ("POWEROFF", None),
            ("Reboot now", None),
            (" SHUTDOWN ", None),
            ("rebot", None),
            ("get name", None),
        ] {
            assert_eq!(classify_no_reply_command(cmd), want, "{cmd}");
        }
        assert!(is_remote_region_load_command("region load"));
        assert!(is_remote_region_load_command("  REGION   LOAD "));
        assert!(is_remote_region_load_command("01|region load"));
        assert!(is_remote_region_load_command("  01| region load"));
        assert!(!is_remote_region_load_command("region"));
        assert!(!is_remote_region_load_command("region save"));
        assert!(!is_remote_region_load_command("get region load"));
        assert!(is_admin_password_change_command("  password newpass"));
        assert!(!is_admin_password_change_command("PASSWORD newpass"));
        assert!(!is_admin_password_change_command("password   "));
        assert_eq!(
            rewrite_remote_cli_command("clock sync", 1_700_000_000),
            "time 1700000000"
        );
        assert!(validate_sensor_command(" ").is_ok());
        assert!(validate_sensor_command(&"a".repeat(MAX_DIRECT_MESSAGE_LENGTH)).is_ok());
        assert_eq!(
            validate_sensor_command(&"a".repeat(MAX_DIRECT_MESSAGE_LENGTH + 1)),
            Err(OpError::InvalidSensorSetting)
        );
    }

    #[test]
    fn sensor_settings_page_and_reply_parsing_matches_firmware() {
        assert_eq!(
            parse_sensor_settings_page("no custom var", 0).unwrap(),
            SensorSettingsPage {
                total: 0,
                settings: vec![],
                next: None,
            }
        );
        assert_eq!(
            parse_sensor_settings_page("no custom var", 1),
            Err(OpError::InvalidResponse)
        );
        assert_eq!(
            parse_sensor_settings_page("2 vars\ngps=1\n... next:1", 0).unwrap(),
            SensorSettingsPage {
                total: 2,
                settings: vec![SensorSetting {
                    key: "gps".into(),
                    value: "1".into(),
                }],
                next: Some(1),
            }
        );
        let header = "2 vars";
        let key_len = SENSOR_TRUNCATED_BODY_PREFIX_BYTES - (header.len() + 1);
        let truncated_key = "k".repeat(key_len);
        let paged = format!("{header}\n{truncated_key}... next:1");
        assert_eq!(
            parse_sensor_settings_page(&paged, 0).unwrap(),
            SensorSettingsPage {
                total: 2,
                settings: vec![SensorSetting {
                    key: truncated_key,
                    value: String::new(),
                }],
                next: Some(1),
            }
        );

        let val_len = key_len - 2;
        let truncated_val = "v".repeat(val_len);
        let paged_kv = format!("{header}\nk={truncated_val}... next:1");
        assert_eq!(
            parse_sensor_settings_page(&paged_kv, 0).unwrap(),
            SensorSettingsPage {
                total: 2,
                settings: vec![SensorSetting {
                    key: "k".into(),
                    value: truncated_val,
                }],
                next: Some(1),
            }
        );

        let utf8_split_val = format!("{}é", "v".repeat(val_len - 1));
        let paged_mid_utf8 = format!("{header}\nk={utf8_split_val}... next:1");
        assert_eq!(
            parse_sensor_settings_page(&paged_mid_utf8, 0),
            Err(OpError::InvalidResponse)
        );

        let utf8_exact_val = format!("{}é", "v".repeat(val_len - 2));
        let paged_exact_utf8 = format!("{header}\nk={utf8_exact_val}... next:1");
        assert_eq!(
            parse_sensor_settings_page(&paged_exact_utf8, 0).unwrap(),
            SensorSettingsPage {
                total: 2,
                settings: vec![SensorSetting {
                    key: "k".into(),
                    value: utf8_exact_val,
                }],
                next: Some(1),
            }
        );

        assert_eq!(
            parse_sensor_settings_page("1 vars\nmalformed_no_equals", 0),
            Err(OpError::InvalidResponse)
        );
        assert_eq!(
            parse_sensor_settings_page("2 vars\ngps=1\nmalformed_no_equals", 0),
            Err(OpError::InvalidResponse)
        );

        assert_eq!(validate_sensor_setting_reply("ok"), Ok(()));
        assert_eq!(
            validate_sensor_setting_reply("can't find custom var"),
            Err(OpError::SensorSettingRejected)
        );
        assert_eq!(
            validate_sensor_setting_reply("ERR"),
            Err(OpError::InvalidResponse)
        );
    }

    #[test]
    fn region_tree_default_scope_and_remote_settings_validation_match_firmware() {
        let parsed = parse_region_tree("* F\n on^ F\n  gta\n");
        assert_eq!(
            parsed,
            vec![
                RepeaterRegionEntry {
                    name: "*".into(),
                    parent_name: None,
                    depth: 0,
                    flood_allowed: true,
                    is_home: false,
                },
                RepeaterRegionEntry {
                    name: "on".into(),
                    parent_name: Some("*".into()),
                    depth: 1,
                    flood_allowed: true,
                    is_home: true,
                },
                RepeaterRegionEntry {
                    name: "gta".into(),
                    parent_name: Some("on".into()),
                    depth: 2,
                    flood_allowed: false,
                    is_home: false,
                },
            ]
        );
        assert_eq!(
            parse_region_tree("* F\r\n on F\r\n"),
            parse_region_tree("* F\n on F\n")
        );
        assert!(parse_region_tree("* F\n on F").is_empty());
        assert!(parse_region_tree("* F\n   gta F\n").is_empty());
        assert!(parse_region_tree("* F\n foo bar F\n").is_empty());
        let saturated = format!(
            "{}\n",
            "a".repeat(FIRMWARE_REGION_DUMP_MAX_PAYLOAD_BYTES - 1)
        );
        assert!(parse_region_tree(&saturated).is_empty());

        assert_eq!(
            parse_default_scope_reply("> default scope is <null>"),
            Some(ParsedDefaultScope::Cleared)
        );
        assert_eq!(
            parse_default_scope_reply("Default scope is *"),
            Some(ParsedDefaultScope::Cleared)
        );
        assert_eq!(
            parse_default_scope_reply("default scope is now #on"),
            Some(ParsedDefaultScope::Named { name: "#on".into() })
        );
        assert_eq!(parse_default_scope_reply("ERR: unknown"), None);

        let ok_b = validate_remote_behavior_fields(Some(0), Some(24), Some(64));
        assert!(
            !ok_b.advert_interval_invalid
                && !ok_b.flood_interval_invalid
                && !ok_b.flood_max_hops_invalid
        );
        let bad_b = validate_remote_behavior_fields(Some(59), Some(2), Some(65));
        assert!(
            bad_b.advert_interval_invalid
                && bad_b.flood_interval_invalid
                && bad_b.flood_max_hops_invalid
        );

        let bad_id =
            validate_remote_identity_fields(Some(&"a".repeat(32)), Some(f64::NAN), Some(181.0));
        assert!(
            bad_id.name_too_long && bad_id.latitude_out_of_range && bad_id.longitude_out_of_range
        );

        assert_eq!(MAX_REGION_NAME_BYTES, 30);
        assert_eq!(remote_node_settings_limits().max_region_name_bytes, 30);
        let max_region = "r".repeat(30);
        assert_eq!(
            validate_region_token(&max_region, Some(MAX_REGION_NAME_BYTES)),
            Ok(max_region.as_str())
        );
        let too_long_region = "r".repeat(31);
        assert_eq!(
            validate_region_token(&too_long_region, Some(MAX_REGION_NAME_BYTES)),
            Err(OpError::InvalidInput)
        );
    }

    #[test]
    fn cli_stdout_scrapers_clock_sync_sensor_and_telemetry_base_grant_helpers() {
        assert_eq!(strip_cli_prompt("  > value  "), "value");
        assert_eq!(strip_cli_prompt(">"), "");
        assert_eq!(strip_cli_prompt("plain"), "plain");

        assert_eq!(strip_cli_error_prefix("ERR: denied"), "denied");
        assert_eq!(
            strip_cli_error_prefix("Err - unknown region"),
            "unknown region"
        );
        assert_eq!(strip_cli_error_prefix("Error, bad"), "bad");
        assert_eq!(strip_cli_error_prefix("ERR: "), "");

        let reading = parse_remote_clock_reading("OK - clock set: 06:40 - 18/4/2025 UTC").unwrap();
        assert_eq!(reading.formatted_utc, "06:40 - 18/4/2025 UTC");
        assert_eq!(reading.utc_epoch_seconds, 1_744_958_400);
        let leap = parse_remote_clock_reading("> 23:59 - 29/2/2024 UTC").unwrap();
        assert_eq!(leap.formatted_utc, "23:59 - 29/2/2024 UTC");
        assert_eq!(leap.utc_epoch_seconds, 1_709_251_140);
        for bad in [
            "24:00 - 18/4/2025 UTC",
            "12:60 - 18/4/2025 UTC",
            "12:00 - 29/2/2025 UTC",
            "12:00 - 31/4/2025 UTC",
            "12:00 - 0/4/2025 UTC",
            "12:00 - 18/13/2025 UTC",
            "12:00 - 18/4/25 UTC",
            "12:5 - 18/4/2025 UTC",
            "123:45 - 18/4/2025 UTC",
            "no clock here",
        ] {
            assert_eq!(parse_remote_clock_reading(bad), None, "{bad}");
        }

        assert_eq!(
            classify_clock_sync_response("OK - clock set: 06:40 - 18/4/2025 UTC"),
            ClockSyncOutcome::Synced {
                clock: Some(reading),
            }
        );
        assert_eq!(
            classify_clock_sync_response("OK"),
            ClockSyncOutcome::Synced { clock: None }
        );
        assert_eq!(
            classify_clock_sync_response("ERR: clock cannot go backwards"),
            ClockSyncOutcome::ClockAhead
        );
        assert_eq!(
            classify_clock_sync_response("ERR: rtc fault"),
            ClockSyncOutcome::Failed {
                message: "rtc fault".into(),
            }
        );
        assert_eq!(
            classify_clock_sync_response("unexpected"),
            ClockSyncOutcome::Unexpected {
                response: "unexpected".into(),
            }
        );

        assert_eq!(
            classify_remote_advert_response("OK"),
            RemoteAdvertOutcome::Sent
        );
        assert_eq!(
            classify_remote_advert_response("ERR: rate limited"),
            RemoteAdvertOutcome::Failed {
                message: "rate limited".into(),
            }
        );
        assert_eq!(
            classify_remote_advert_response("Unknown command"),
            RemoteAdvertOutcome::Failed {
                message: "Unknown command".into(),
            }
        );

        assert_eq!(
            parse_room_guest_password_reply("> guest123").as_str(),
            "guest123"
        );
        assert_eq!(parse_room_guest_password_reply("> OK").as_str(), "OK");
        assert_eq!(parse_room_guest_password_reply("> ").as_str(), "");
        assert_eq!(parse_room_guest_password_reply("OK").as_str(), "");
        assert_eq!(
            parse_room_guest_password_reply("ERR: unsupported").as_str(),
            ""
        );

        assert_eq!(parse_room_allow_read_only_reply("> on"), Ok(true));
        assert_eq!(parse_room_allow_read_only_reply("> OFF"), Ok(false));
        assert_eq!(
            parse_room_allow_read_only_reply("maybe"),
            Err(OpError::InvalidResponse)
        );

        assert_eq!(parse_sensor_get_value("> 1"), Ok(Some("1".into())));
        assert_eq!(parse_sensor_get_value("null"), Ok(None));
        assert_eq!(parse_sensor_get_value("1"), Err(OpError::InvalidResponse));

        assert_eq!(
            validate_sensor_setting_reply("ERR: bad value"),
            Err(OpError::SensorSettingRejected)
        );
        assert_eq!(
            validate_sensor_setting_reply("Err - out of range"),
            Err(OpError::SensorSettingRejected)
        );
        assert_eq!(
            format_sensor_set_command("gps", "1"),
            Ok("sensor set gps 1".into())
        );
        assert_eq!(
            format_sensor_set_command("bad key", "1"),
            Err(OpError::InvalidSensorSetting)
        );
        assert_eq!(
            format_sensor_set_command("gps", &"x".repeat(SENSOR_MAX_COMMAND_BYTES)),
            Err(OpError::InvalidSensorSetting)
        );

        assert_eq!(
            display_owner_info("Alice|Bob\r\nCarol"),
            "Alice\nBob\nCarol"
        );
        assert_eq!(wire_owner_info("Alice\r\nBob\nCarol"), "Alice|Bob|Carol");

        assert_eq!(TELEMETRY_AUDIENCE_CONTACTS, 1);
        let mut params = OtherParamsConfig {
            manual_add_contacts: false,
            telemetry_mode_base: TELEMETRY_AUDIENCE_CONTACTS,
            telemetry_mode_location: TELEMETRY_AUDIENCE_CONTACTS,
            telemetry_mode_environment: 0,
            advertisement_location_policy: 0,
            multi_acks: 0,
        };
        assert!(contact_needs_telemetry_base_grant(
            ContactFlags::TELEMETRY_LOCATION.0,
            &params
        ));
        assert!(!contact_needs_telemetry_base_grant(
            ContactFlags::TELEMETRY_BASE.0 | ContactFlags::TELEMETRY_LOCATION.0,
            &params
        ));
        assert!(!contact_needs_telemetry_base_grant(
            ContactFlags::TELEMETRY_ENVIRONMENT.0,
            &params
        ));
        params.telemetry_mode_base = 0;
        assert!(!contact_needs_telemetry_base_grant(
            ContactFlags::TELEMETRY_LOCATION.0,
            &params
        ));
        params.telemetry_mode_base = 2;
        assert!(!contact_needs_telemetry_base_grant(
            ContactFlags::TELEMETRY_LOCATION.0,
            &params
        ));
    }

    #[test]
    fn region_truncation_parsers_and_validate_region_token_match_firmware() {
        let mut dump = String::from("* F\n");
        for i in 0..16 {
            dump.push_str(&format!(" region-{i:02} F\n"));
        }
        let truncated = &dump[..FIRMWARE_REGION_DUMP_MAX_PAYLOAD_BYTES];
        assert!(parse_region_tree(truncated).is_empty());
        let prefix = parse_region_tree_prefix(truncated).expect("truncated prefix parses");
        assert!(prefix.truncated);
        assert!(prefix.entries.len() >= 10);
        assert_eq!(prefix.entries[0].name, "*");
        assert!(parse_region_tree_prefix("Err - ??").is_none());

        assert_eq!(
            parse_region_name_list_reply("*,#us-west,ca"),
            Ok(vec!["*".into(), "us-west".into(), "ca".into()])
        );
        assert_eq!(parse_region_name_list_reply("-none-"), Ok(Vec::new()));
        assert!(parse_region_name_list_reply("Err - ??").is_err());

        assert_eq!(
            parse_region_get_reply(" #bay (#us-west) F"),
            Some(ParsedRegionGetEntry {
                name: "bay".into(),
                parent_name: Some("us-west".into()),
                flood_allowed: true,
            })
        );
        assert_eq!(
            parse_region_get_reply(" #eu "),
            Some(ParsedRegionGetEntry {
                name: "eu".into(),
                parent_name: Some("*".into()),
                flood_allowed: false,
            })
        );
        assert_eq!(parse_region_get_reply("Err - unknown region"), None);
        assert_eq!(parse_region_home_reply(" home is #bay"), Some("bay".into()));

        let tree = reconstruct_region_tree(
            vec![
                RepeaterRegionEntry {
                    name: "*".into(),
                    parent_name: None,
                    depth: 0,
                    flood_allowed: true,
                    is_home: false,
                },
                RepeaterRegionEntry {
                    name: "bay".into(),
                    parent_name: Some("us-west".into()),
                    depth: 1,
                    flood_allowed: true,
                    is_home: false,
                },
                RepeaterRegionEntry {
                    name: "us-west".into(),
                    parent_name: Some("*".into()),
                    depth: 1,
                    flood_allowed: false,
                    is_home: false,
                },
            ],
            Some("bay"),
        );
        assert_eq!(tree.len(), 3);
        assert_eq!(
            (tree[0].name.as_str(), tree[0].depth, tree[0].is_home),
            ("*", 0, false)
        );
        assert_eq!(
            (
                tree[1].name.as_str(),
                tree[1].depth,
                tree[1].parent_name.as_deref()
            ),
            ("us-west", 1, Some("*"))
        );
        assert_eq!(
            (
                tree[2].name.as_str(),
                tree[2].depth,
                tree[2].parent_name.as_deref(),
                tree[2].is_home
            ),
            ("bay", 2, Some("us-west"), true)
        );

        for ok in ["us-west", "#bay99", "$priv", "café"] {
            assert_eq!(validate_region_token(ok, None), Ok(ok));
        }
        for bad in [
            "", "*", "a.b", "a/b", "a:b", "a+b", "a@b", "a!b", "a b", "a\x07b",
        ] {
            assert_eq!(validate_region_token(bad, None), Err(OpError::InvalidInput));
        }
    }
}
