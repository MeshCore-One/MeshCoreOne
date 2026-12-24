pub const fn contains_braces(s: &str) -> bool {
    let bytes = s.as_bytes();
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'{' || bytes[i] == b'}' {
            return true;
        }
        i += 1;
    }
    false
}

pub struct LogRedaction;

impl LogRedaction {
    const MAX_UNREDACTED_CMD_CHARS: usize = 40;
    const PASSWORD_PLACEHOLDER: &'static str = "[REDACTED]";
    const REDACTED_SET_KEYS: &'static [&'static str] = &[
        "password",
        "guest.password",
        "ro.password",
        "wifi.pwd",
        "wifi.ssid",
        "pin",
        "bridge.secret",
        "prv.key",
    ];

    pub fn cli_command(command: &str) -> String {
        let trimmed = command.trim();
        let bytes = trimmed.as_bytes();
        let (wire_tag, body) =
            if bytes.len() >= 3 && bytes[0].is_ascii() && bytes[1].is_ascii() && bytes[2] == b'|' {
                (&trimmed[..3], trimmed[3..].trim_start())
            } else {
                ("", trimmed)
            };

        let mut parts = body.split_whitespace();
        let first = parts.next();
        let second = parts.next();
        let third = parts.next();

        if let (Some(cmd), Some(_)) = (first, second)
            && cmd.eq_ignore_ascii_case("password")
        {
            return format!("{wire_tag}{cmd} {}", Self::PASSWORD_PLACEHOLDER);
        }

        if let (Some(cmd), Some(key), Some(_)) = (first, second, third)
            && cmd.eq_ignore_ascii_case("set")
            && Self::REDACTED_SET_KEYS
                .iter()
                .any(|k| k.eq_ignore_ascii_case(key))
        {
            return format!("{wire_tag}{cmd} {key} {}", Self::PASSWORD_PLACEHOLDER);
        }

        if command.chars().count() <= Self::MAX_UNREDACTED_CMD_CHARS {
            command.to_string()
        } else {
            let truncated: String = command
                .chars()
                .take(Self::MAX_UNREDACTED_CMD_CHARS)
                .collect();
            format!("{truncated}...")
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cli_redaction_truncates_on_unicode_scalar_boundary() {
        let cmd = "set wifi.pwd secret123";
        assert_eq!(LogRedaction::cli_command(cmd), "set wifi.pwd [REDACTED]");

        let emoji_cmd =
            "echo 🔥🔥🔥🔥🔥🔥🔥🔥🔥🔥🔥🔥🔥🔥🔥🔥🔥🔥🔥🔥🔥🔥🔥🔥🔥🔥🔥🔥🔥🔥🔥🔥🔥🔥🔥🔥🔥🔥🔥🔥";
        let redacted = LogRedaction::cli_command(emoji_cmd);
        assert!(redacted.ends_with("..."));
    }

    #[test]
    fn cli_redaction_strips_optional_wire_tags_before_secret_matching() {
        assert_eq!(
            LogRedaction::cli_command("00|password hunter2"),
            "00|password [REDACTED]"
        );
        assert_eq!(
            LogRedaction::cli_command("AF|  set wifi.pwd MySecretPass"),
            "AF|set wifi.pwd [REDACTED]"
        );
        assert_eq!(
            LogRedaction::cli_command("0A|SET WIFI.SSID MyHomeNet"),
            "0A|SET WIFI.SSID [REDACTED]"
        );
        assert_eq!(
            LogRedaction::cli_command("z9|set guest.password supersecret"),
            "z9|set guest.password [REDACTED]"
        );
        assert_eq!(
            LogRedaction::cli_command("02|set ro.password ropass"),
            "02|set ro.password [REDACTED]"
        );
        assert_eq!(
            LogRedaction::cli_command("!!|set bridge.secret tok123"),
            "!!|set bridge.secret [REDACTED]"
        );
        assert_eq!(
            LogRedaction::cli_command("aB|set prv.key deadbeef"),
            "aB|set prv.key [REDACTED]"
        );
        assert_eq!(LogRedaction::cli_command("01|get name"), "01|get name");
    }
}
