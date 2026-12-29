use crate::error::OpError;
use mc1_codecs::log_redaction::{SensitiveCliKeyClass, classify_sensitive_cli_key};

pub struct RadioCliKey;

impl RadioCliKey {
    pub const WIFI_ENABLED: &'static str = "wifi.enabled";
    pub const WIFI_SSID: &'static str = "wifi.ssid";
    pub const WIFI_STATUS: &'static str = "wifi.status";
    pub const WIFI_IP: &'static str = "wifi.ip";
    pub const WIFI_PASSWORD: &'static str = "wifi.pwd";
    pub const WIFI_CLEAR: &'static str = "wifi.clear";
    pub const TIMEZONE_OFFSET: &'static str = "tz.offset";
}

pub fn strip_trailing_line_endings(text: &str) -> &str {
    text.trim_end_matches(['\r', '\n'])
}

pub fn is_secret_cli_command(command: &str) -> bool {
    let (_, body) = meshcore::split_cli_wire_prefix(command);
    let mut parts = body.trim_start_matches(' ').split_ascii_whitespace();
    let Some(verb) = parts.next() else {
        return false;
    };
    if verb.eq_ignore_ascii_case("password") {
        return true;
    }
    let Some(key) = parts.next() else {
        return false;
    };
    (verb.eq_ignore_ascii_case("set") || verb.eq_ignore_ascii_case("get"))
        && classify_sensitive_cli_key(key) == Some(SensitiveCliKeyClass::Secret)
}

pub fn validate_radio_cli_write(reply: &str) -> Result<(), OpError> {
    let marker = strip_trailing_line_endings(reply);
    if marker == ">" || marker.starts_with("> ") {
        return Ok(());
    }
    match meshcore::CliResponse::parse(marker, None) {
        meshcore::CliResponse::Ok => Ok(()),
        meshcore::CliResponse::Error(text) | meshcore::CliResponse::UnknownCommand(text) => {
            Err(OpError::RadioCliRejected(text))
        }
        _ => Err(OpError::InvalidResponse),
    }
}

pub fn parse_radio_cli_get_reply(reply: &str) -> Result<Option<String>, OpError> {
    let marker = strip_trailing_line_endings(reply);
    if let Some(value) = marker.strip_prefix("> ") {
        return Ok(Some(value.to_owned()));
    }
    if marker == ">" {
        return Ok(Some(String::new()));
    }
    match meshcore::CliResponse::parse(marker, None) {
        meshcore::CliResponse::UnknownCommand(_) => Ok(None),
        meshcore::CliResponse::Error(text) => Err(OpError::RadioCliRejected(text)),
        _ => Err(OpError::InvalidResponse),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::radio_wifi::validate_wifi_credentials;
    use mc1_store::log_redaction;

    #[test]
    fn radio_cli_write_and_get_classify_firmware_replies() {
        assert_eq!(validate_radio_cli_write("OK\r\n"), Ok(()));
        assert_eq!(validate_radio_cli_write("OK - saved"), Ok(()));
        assert_eq!(validate_radio_cli_write("> 1"), Ok(()));
        assert_eq!(
            validate_radio_cli_write("ERR: denied"),
            Err(OpError::RadioCliRejected("ERR: denied".to_owned()))
        );
        assert_eq!(
            validate_radio_cli_write("Unknown command"),
            Err(OpError::RadioCliRejected("Unknown command".to_owned()))
        );
        assert_eq!(
            validate_radio_cli_write("??: wifi.enabled"),
            Err(OpError::RadioCliRejected("??: wifi.enabled".to_owned()))
        );
        assert_eq!(
            validate_radio_cli_write("??:wifi.enabled"),
            Err(OpError::RadioCliRejected("??:wifi.enabled".to_owned()))
        );
        assert_eq!(
            validate_radio_cli_write("unknown config: wifi.enabled"),
            Err(OpError::RadioCliRejected(
                "unknown config: wifi.enabled".to_owned()
            ))
        );
        assert_eq!(
            validate_radio_cli_write("unexpected text"),
            Err(OpError::InvalidResponse)
        );

        assert_eq!(
            parse_radio_cli_get_reply("> my ssid \r\n"),
            Ok(Some("my ssid ".to_owned()))
        );
        assert_eq!(parse_radio_cli_get_reply("> "), Ok(Some(String::new())));
        assert_eq!(parse_radio_cli_get_reply("??: foo"), Ok(None));
        assert_eq!(parse_radio_cli_get_reply("??:foo"), Ok(None));
        assert_eq!(parse_radio_cli_get_reply("unknown config: foo"), Ok(None));
        assert_eq!(parse_radio_cli_get_reply("Unknown command"), Ok(None));
        assert_eq!(
            parse_radio_cli_get_reply("ERR: unsupported"),
            Err(OpError::RadioCliRejected("ERR: unsupported".to_owned()))
        );
        assert_eq!(
            parse_radio_cli_get_reply("OK"),
            Err(OpError::InvalidResponse)
        );
        assert_eq!(
            parse_radio_cli_get_reply("unexpected"),
            Err(OpError::InvalidResponse)
        );
    }

    #[test]
    fn wifi_credentials_and_secret_cli_redaction() {
        assert!(validate_wifi_credentials("MeshNet", ""));
        assert!(validate_wifi_credentials(&"a".repeat(32), &"p".repeat(63)));
        assert!(!validate_wifi_credentials("", "secret"));
        assert!(!validate_wifi_credentials(&"a".repeat(33), "secret"));
        assert!(!validate_wifi_credentials("MeshNet", &"p".repeat(64)));
        assert!(!validate_wifi_credentials("Mesh\nNet", "secret"));
        assert!(!validate_wifi_credentials("MeshNet", "bad\0pass"));

        assert!(is_secret_cli_command("password hunter2"));
        assert!(is_secret_cli_command("0A|set wifi.pwd secret"));
        assert!(is_secret_cli_command("set wifi.password secret"));
        assert!(is_secret_cli_command("get wifi.password"));
        assert!(is_secret_cli_command("set admin.password secret"));
        assert!(is_secret_cli_command("get admin.password"));
        assert!(is_secret_cli_command("set guest.password gp"));
        assert!(is_secret_cli_command("get ro.password"));
        assert!(is_secret_cli_command("set bridge.secret tok"));
        assert!(is_secret_cli_command("get prv.key"));
        assert!(is_secret_cli_command("set pin 123456"));
        assert!(!is_secret_cli_command("set wifi.ssid MyHomeNet"));
        assert!(!is_secret_cli_command("get wifi.ssid"));
        assert!(!is_secret_cli_command("get name"));
        assert!(!is_secret_cli_command("set name Alice"));

        assert_eq!(
            log_redaction::cli_command("set wifi.pwd secret"),
            "set wifi.pwd [REDACTED]"
        );
        assert_eq!(
            log_redaction::cli_command("0A|password hunter2"),
            "0A|password [REDACTED]"
        );
        assert_eq!(log_redaction::cli_command("0A|get name"), "0A|get name");
    }
}
