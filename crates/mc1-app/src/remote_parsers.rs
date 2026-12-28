use crate::error::OpError;
use mc1_store::store::rooms::{
    REMOTE_NODE_ROLE_ROOM_SERVER, ROOM_PERMISSION_ADMIN, ROOM_PERMISSION_GUEST,
    ROOM_PERMISSION_READ_WRITE,
};
use meshcore::CliResponse;
use meshcore::protocol_limits::{MAX_DIRECT_MESSAGE_LENGTH, MAX_REMOTE_PASSWORD_BYTES};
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
const SENSOR_TRUNCATED_BODY_PREFIX_BYTES: usize = 143;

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
}
