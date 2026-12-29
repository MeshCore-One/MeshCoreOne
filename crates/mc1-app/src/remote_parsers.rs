use crate::error::OpError;
use mc1_store::store::rooms::{
    REMOTE_NODE_ROLE_ROOM_SERVER, ROOM_PERMISSION_ADMIN, ROOM_PERMISSION_GUEST,
    ROOM_PERMISSION_READ_WRITE,
};
use meshcore::CliResponse;
use meshcore::protocol_limits::{
    MAX_DIRECT_MESSAGE_LENGTH, MAX_REMOTE_PASSWORD_BYTES, MAX_USABLE_NAME_BYTES,
};
use meshcore::{PERM_ACL_ADMIN, PERM_ACL_READ_WRITE, PERM_ACL_ROLE_MASK};

use std::collections::BTreeSet;

const CLI_IGNORED_SPACE: u8 = 0x20;
const CLOCK_SYNC_COMMAND: &str = "clock sync";
const TIME_COMMAND_PREFIX: &str = "time ";
const PASSWORD_CHANGED_PREFIX: &str = "password now:";
const EMPTY_SENSOR_LIST_RESPONSE: &str = "no custom var";
const SENSOR_LIST_COUNT_SUFFIX: &str = " vars";
const SENSOR_NEXT_PAGE_PREFIX: &str = "... next:";
const SENSOR_ACCEPTED_SET_RESPONSE: &str = "ok";
const SENSOR_REJECTED_SET_RESPONSE: &str = "can't find custom var";
const CLI_REPLY_MAX_BYTES: usize = 160;
const SENSOR_NEXT_RESERVE_BYTES: usize = 16;
const NUL_BYTE_LEN: usize = 1;
pub const SENSOR_TRUNCATED_BODY_PREFIX_BYTES: usize =
    CLI_REPLY_MAX_BYTES - SENSOR_NEXT_RESERVE_BYTES - NUL_BYTE_LEN;
const _: () = assert!(SENSOR_TRUNCATED_BODY_PREFIX_BYTES == 143);

pub const FIRMWARE_REGION_DUMP_MAX_PAYLOAD_BYTES: usize = CLI_REPLY_MAX_BYTES - NUL_BYTE_LEN;
const _: () = assert!(FIRMWARE_REGION_DUMP_MAX_PAYLOAD_BYTES == 159);
pub const MAX_REGION_NAME_BYTES: usize = MAX_USABLE_NAME_BYTES;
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

pub fn parse_region_tree(response: &str) -> Vec<RepeaterRegionEntry> {
    if response.len() >= FIRMWARE_REGION_DUMP_MAX_PAYLOAD_BYTES || !response.ends_with('\n') {
        return Vec::new();
    }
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
    } else if response == SENSOR_REJECTED_SET_RESPONSE {
        Err(OpError::SensorSettingRejected)
    } else {
        Err(OpError::InvalidResponse)
    }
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
    }
}
