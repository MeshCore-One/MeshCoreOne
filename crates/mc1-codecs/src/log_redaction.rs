use crate::grapheme::truncate_graphemes;

pub const PASSWORD_PLACEHOLDER: &str = "[REDACTED]";
pub const MAX_UNREDACTED_CMD_GRAPHEMES: usize = 40;

const SENSITIVE_CLI_KEYS: &[&str] = &[
    "password",
    "guest.password",
    "admin.password",
    "ro.password",
    "wifi.pwd",
    "wifi.password",
    "wifi.ssid",
    "pin",
    "bridge.secret",
    "prv.key",
];

const SENSITIVE_KV_KEYS: &[&str] = &[
    "guest.password",
    "admin.password",
    "wifi.password",
    "bridge.secret",
    "ro.password",
    "wifi.ssid",
    "wifi.pwd",
    "password",
    "prv.key",
    "secret",
    "pin",
];

const MESHCORE_URI_PREFIX: &str = "meshcore://";
const URI_SECRET_PARAMS: &[&str] = &["password", "secret", "key", "psk"];

pub struct LogRedaction;

impl LogRedaction {
    pub fn node_name(name: &str) -> String {
        node_name(name)
    }

    pub fn cli_command(command: &str) -> String {
        cli_command(command)
    }

    pub fn cli_response(response: &str, command: Option<&str>, max_graphemes: usize) -> String {
        cli_response(response, command, max_graphemes)
    }

    pub fn redact_text(text: &str) -> String {
        redact_text(text)
    }
}

pub fn node_name(name: &str) -> String {
    let prefix = truncate_graphemes(name, 3);
    if prefix.len() == name.len() {
        "***".to_owned()
    } else {
        format!("{prefix}***")
    }
}

pub fn cli_command(command: &str) -> String {
    let (wire_tag, body) = strip_wire_tag(command.trim());
    let mut parts = body.split_whitespace();
    let first = parts.next();
    let second = parts.next();
    let third = parts.next();

    if let (Some(cmd), Some(_)) = (first, second)
        && cmd.eq_ignore_ascii_case("password")
    {
        return format!("{wire_tag}{cmd} {PASSWORD_PLACEHOLDER}");
    }

    if let (Some(cmd), Some(key), Some(_)) = (first, second, third)
        && cmd.eq_ignore_ascii_case("set")
        && is_sensitive_cli_key(key)
    {
        return format!("{wire_tag}{cmd} {key} {PASSWORD_PLACEHOLDER}");
    }

    truncate_with_ellipsis(command, MAX_UNREDACTED_CMD_GRAPHEMES)
}

pub fn cli_response(response: &str, command: Option<&str>, max_graphemes: usize) -> String {
    if let Some(cmd) = command {
        let (_, body) = strip_wire_tag(cmd.trim());
        let mut parts = body.split_whitespace();
        if let (Some(first), Some(key)) = (parts.next(), parts.next())
            && first.eq_ignore_ascii_case("get")
            && is_sensitive_cli_key(key)
        {
            return if response.trim_start().starts_with('>') {
                format!("> {PASSWORD_PLACEHOLDER}")
            } else {
                PASSWORD_PLACEHOLDER.to_owned()
            };
        }
    }

    let trimmed = response.trim();
    let after_prompt = trimmed.strip_prefix('>').map_or(trimmed, str::trim_start);
    let sanitized =
        if after_prompt.len() >= 64 && after_prompt.bytes().all(|b| b.is_ascii_hexdigit()) {
            if trimmed.starts_with('>') {
                format!("> {PASSWORD_PLACEHOLDER}")
            } else {
                PASSWORD_PLACEHOLDER.to_owned()
            }
        } else {
            redact_text(response)
        };

    truncate_with_ellipsis(&sanitized, max_graphemes)
}

pub fn redact_text(text: &str) -> String {
    let pass1 = scrub_uris_and_kv(text);
    let (pass2, hex_changed) = scrub_bare_hex(&pass1);
    if hex_changed {
        // Replacing a 32-hex run immediately before a KV key turns its word boundary into `]`.
        scrub_uris_and_kv(&pass2)
    } else {
        pass2
    }
}

fn strip_wire_tag(trimmed: &str) -> (&str, &str) {
    let bytes = trimmed.as_bytes();
    if bytes.len() >= 3
        && bytes[0].is_ascii()
        && bytes[1].is_ascii()
        && bytes[2] == b'|'
        && let Some((tag, rest)) = trimmed.split_at_checked(3)
    {
        return (tag, rest.trim_start());
    }
    ("", trimmed)
}

fn is_sensitive_cli_key(key: &str) -> bool {
    SENSITIVE_CLI_KEYS
        .iter()
        .any(|k| k.eq_ignore_ascii_case(key))
}

fn truncate_with_ellipsis(text: &str, max_graphemes: usize) -> String {
    let prefix = truncate_graphemes(text, max_graphemes);
    if prefix.len() == text.len() {
        text.to_owned()
    } else {
        format!("{prefix}...")
    }
}

fn is_ascii_word(b: u8) -> bool {
    b.is_ascii_alphanumeric() || b == b'_'
}

fn is_stop_char(c: char) -> bool {
    c.is_whitespace() || matches!(c, '"' | '\'' | '<' | '>' | ')' | ',' | ';' | ']' | '}')
}

fn starts_with_ascii_ignore_case(haystack: &str, needle: &str) -> bool {
    haystack
        .as_bytes()
        .get(..needle.len())
        .is_some_and(|head| head.eq_ignore_ascii_case(needle.as_bytes()))
}

fn scrub_uris_and_kv(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    let mut seg_start = 0usize;
    let mut i = 0usize;

    while let Some(rest) = text.get(i..) {
        if rest.is_empty() {
            break;
        }
        if starts_with_ascii_ignore_case(rest, MESHCORE_URI_PREFIX) {
            let uri_end = scan_meshcore_uri_end(text, i + MESHCORE_URI_PREFIX.len());
            if uri_end > i + MESHCORE_URI_PREFIX.len() {
                if let Some(prefix) = text.get(seg_start..i) {
                    scrub_sensitive_kv_into(prefix, &mut out);
                }
                if let Some(uri) = text.get(i..uri_end) {
                    scrub_meshcore_uri_into(uri, &mut out);
                }
                i = uri_end;
                seg_start = uri_end;
                continue;
            }
        }
        let Some(ch) = rest.chars().next() else {
            break;
        };
        i += ch.len_utf8();
    }

    if let Some(tail) = text.get(seg_start..) {
        scrub_sensitive_kv_into(tail, &mut out);
    }
    out
}

fn scan_meshcore_uri_end(text: &str, start: usize) -> usize {
    let mut pos = start;
    while let Some(rest) = text.get(pos..) {
        if rest.is_empty() {
            break;
        }
        if rest.starts_with(PASSWORD_PLACEHOLDER) {
            pos += PASSWORD_PLACEHOLDER.len();
            continue;
        }
        let Some(ch) = rest.chars().next() else {
            break;
        };
        if is_stop_char(ch) {
            break;
        }
        pos += ch.len_utf8();
    }
    pos
}

fn scrub_meshcore_uri_into(uri: &str, out: &mut String) {
    let mut i = 0usize;
    while let Some(rest) = uri.get(i..) {
        if rest.is_empty() {
            break;
        }
        if let Some(first) = rest.as_bytes().first().copied()
            && matches!(first, b'?' | b'&' | b'#')
            && let Some(after_delim) = rest.get(1..)
            && let Some(param_len) = match_uri_secret_param(after_delim)
        {
            let eq_end = i + 1 + param_len + 1;
            let val_end = scan_uri_param_value_end(uri, eq_end);
            if val_end > eq_end {
                if let Some(prefix) = uri.get(i..eq_end) {
                    out.push_str(prefix);
                }
                out.push_str(PASSWORD_PLACEHOLDER);
                i = val_end;
                continue;
            }
        }
        let Some(ch) = rest.chars().next() else {
            break;
        };
        out.push(ch);
        i += ch.len_utf8();
    }
}

fn match_uri_secret_param(s: &str) -> Option<usize> {
    for &param in URI_SECRET_PARAMS {
        if starts_with_ascii_ignore_case(s, param) && s.as_bytes().get(param.len()) == Some(&b'=') {
            return Some(param.len());
        }
    }
    None
}

fn scan_uri_param_value_end(uri: &str, start: usize) -> usize {
    let mut pos = start;
    while let Some(rest) = uri.get(pos..) {
        if rest.is_empty() {
            break;
        }
        if rest.starts_with(PASSWORD_PLACEHOLDER) {
            pos += PASSWORD_PLACEHOLDER.len();
            continue;
        }
        let Some(ch) = rest.chars().next() else {
            break;
        };
        if ch == '&' || ch == '#' || is_stop_char(ch) {
            break;
        }
        pos += ch.len_utf8();
    }
    pos
}

fn scrub_sensitive_kv_into(segment: &str, out: &mut String) {
    let bytes = segment.as_bytes();
    let mut unclosed_double_until = 0usize;
    let mut unclosed_single_until = 0usize;
    let mut i = 0usize;

    while let Some(rest) = segment.get(i..) {
        if rest.is_empty() {
            break;
        }
        let at_boundary = i == 0 || bytes.get(i - 1).is_none_or(|&b| !is_ascii_word(b));
        if at_boundary
            && let Some(key_len) = match_sensitive_kv_key(rest)
            && let Some(val_start) = scan_kv_separator(segment, i + key_len)
            && let Some(val_end) = scan_kv_value_end(
                segment,
                val_start,
                &mut unclosed_double_until,
                &mut unclosed_single_until,
            )
        {
            if let Some(prefix) = segment.get(i..val_start) {
                out.push_str(prefix);
            }
            out.push_str(PASSWORD_PLACEHOLDER);
            i = val_end;
            continue;
        }

        let Some(ch) = rest.chars().next() else {
            break;
        };
        out.push(ch);
        i += ch.len_utf8();
    }
}

fn match_sensitive_kv_key(s: &str) -> Option<usize> {
    for &key in SENSITIVE_KV_KEYS {
        if starts_with_ascii_ignore_case(s, key) {
            return Some(key.len());
        }
    }
    None
}

fn scan_kv_separator(segment: &str, start: usize) -> Option<usize> {
    let mut pos = skip_whitespace(segment, start);
    let sep = segment.as_bytes().get(pos).copied()?;
    if sep != b':' && sep != b'=' {
        return None;
    }
    pos += 1;
    Some(skip_whitespace(segment, pos))
}

fn skip_whitespace(s: &str, mut pos: usize) -> usize {
    while let Some(rest) = s.get(pos..) {
        let Some(ch) = rest.chars().next() else {
            break;
        };
        if !ch.is_whitespace() {
            break;
        }
        pos += ch.len_utf8();
    }
    pos
}

fn scan_kv_value_end(
    segment: &str,
    val_start: usize,
    unclosed_double_until: &mut usize,
    unclosed_single_until: &mut usize,
) -> Option<usize> {
    let rest = segment.get(val_start..)?;
    let first = rest.as_bytes().first().copied()?;

    if first == b'"' {
        let close = find_closing_quote(segment.as_bytes(), val_start, b'"', unclosed_double_until)?;
        return Some(close + 1);
    }
    if first == b'\'' {
        let close =
            find_closing_quote(segment.as_bytes(), val_start, b'\'', unclosed_single_until)?;
        return Some(close + 1);
    }
    if rest.starts_with(PASSWORD_PLACEHOLDER) {
        return Some(val_start + PASSWORD_PLACEHOLDER.len());
    }

    let mut pos = val_start;
    while let Some(rem) = segment.get(pos..) {
        if rem.is_empty() {
            break;
        }
        if rem.starts_with(PASSWORD_PLACEHOLDER) {
            pos += PASSWORD_PLACEHOLDER.len();
            continue;
        }
        let Some(ch) = rem.chars().next() else {
            break;
        };
        if is_stop_char(ch) {
            break;
        }
        pos += ch.len_utf8();
    }

    (pos > val_start).then_some(pos)
}

fn find_closing_quote(
    bytes: &[u8],
    open_pos: usize,
    quote: u8,
    unclosed_until: &mut usize,
) -> Option<usize> {
    if open_pos < *unclosed_until {
        return None;
    }
    let mut pos = open_pos + 1;
    while let Some(&b) = bytes.get(pos) {
        if b == quote {
            return Some(pos);
        }
        if b == b'\r' || b == b'\n' {
            *unclosed_until = pos;
            return None;
        }
        pos += 1;
    }
    *unclosed_until = bytes.len();
    None
}

fn scrub_bare_hex(text: &str) -> (String, bool) {
    let bytes = text.as_bytes();
    let mut out = String::with_capacity(text.len());
    let mut copy_from = 0usize;
    let mut i = 0usize;
    let mut changed = false;

    while i < bytes.len() {
        if bytes[i].is_ascii_hexdigit() {
            let run_start = i;
            while i < bytes.len() && bytes[i].is_ascii_hexdigit() {
                i += 1;
            }
            let run_len = i - run_start;
            let prev = run_start
                .checked_sub(1)
                .and_then(|idx| bytes.get(idx).copied());
            let next = bytes.get(i).copied();

            let should_redact = if run_len >= 64 {
                prev.is_none_or(|b| !is_ascii_word(b)) && next.is_none_or(|b| !is_ascii_word(b))
            } else if run_len == 32 {
                prev != Some(b'-') && next != Some(b'-')
            } else {
                false
            };

            if should_redact {
                if let Some(chunk) = text.get(copy_from..run_start) {
                    out.push_str(chunk);
                }
                out.push_str(PASSWORD_PLACEHOLDER);
                copy_from = i;
                changed = true;
            }
        } else {
            i += 1;
        }
    }

    if !changed {
        return (text.to_owned(), false);
    }
    if let Some(tail) = text.get(copy_from..) {
        out.push_str(tail);
    }
    (out, true)
}
