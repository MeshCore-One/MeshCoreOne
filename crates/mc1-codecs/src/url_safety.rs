use meshcore::decode_hex_nibble;
use std::collections::BTreeSet;
use std::net::{Ipv4Addr, Ipv6Addr};
use std::str::FromStr;

const ALLOWED_HOSTS: &[&str] = &["media.giphy.com", "i.giphy.com"];

const fn ipv4_cidr(network: [u8; 4], prefix_len: u32) -> (u32, u32) {
    let mask = if prefix_len == 0 {
        0
    } else {
        !0u32 << (32 - prefix_len)
    };
    (u32::from_be_bytes(network), mask)
}

const RESERVED_IPV4_CIDRS: &[(u32, u32)] = &[
    ipv4_cidr([0, 0, 0, 0], 8),
    ipv4_cidr([10, 0, 0, 0], 8),
    ipv4_cidr([100, 64, 0, 0], 10),
    ipv4_cidr([127, 0, 0, 0], 8),
    ipv4_cidr([169, 254, 0, 0], 16),
    ipv4_cidr([172, 16, 0, 0], 12),
    ipv4_cidr([192, 0, 0, 0], 24),
    ipv4_cidr([192, 0, 2, 0], 24),
    ipv4_cidr([192, 168, 0, 0], 16),
    ipv4_cidr([198, 18, 0, 0], 15),
    ipv4_cidr([198, 51, 100, 0], 24),
    ipv4_cidr([203, 0, 113, 0], 24),
    ipv4_cidr([224, 0, 0, 0], 4),
    ipv4_cidr([240, 0, 0, 0], 4),
];

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum IpLiteralClassification {
    NotIpLiteral,
    Public,
    PrivateOrReserved,
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum UrlSafetyEvaluation {
    AllowListed,
    Rejected,
    PublicIpLiteral { host: String },
    NeedsDns { host: String },
}

pub fn evaluate_url_safety(url: &str) -> UrlSafetyEvaluation {
    if url.bytes().any(|b| b <= 0x20 || b == 0x7F)
        || url.chars().any(|c| c.is_whitespace() || c.is_control())
    {
        return UrlSafetyEvaluation::Rejected;
    }

    let Some((scheme, after_colon)) = url.split_once(':') else {
        return UrlSafetyEvaluation::Rejected;
    };
    if !scheme.eq_ignore_ascii_case("http") && !scheme.eq_ignore_ascii_case("https") {
        return UrlSafetyEvaluation::Rejected;
    }
    let Some(after_slashes) = after_colon.strip_prefix("//") else {
        return UrlSafetyEvaluation::Rejected;
    };

    let authority_end = after_slashes
        .find(['/', '?', '#'])
        .unwrap_or(after_slashes.len());
    let Some(authority) = after_slashes.get(..authority_end) else {
        return UrlSafetyEvaluation::Rejected;
    };
    if authority.is_empty() || authority.contains('\\') {
        return UrlSafetyEvaluation::Rejected;
    }

    let host_port = match authority.rsplit_once('@') {
        Some((_, hp)) => hp,
        None => authority,
    };
    if host_port.is_empty() {
        return UrlSafetyEvaluation::Rejected;
    }

    if let Some(after_open) = host_port.strip_prefix('[') {
        let Some((raw_inner, tail)) = after_open.split_once(']') else {
            return UrlSafetyEvaluation::Rejected;
        };
        if !tail.is_empty() {
            let Some(port) = tail.strip_prefix(':') else {
                return UrlSafetyEvaluation::Rejected;
            };
            if !is_valid_port(port) {
                return UrlSafetyEvaluation::Rejected;
            }
        }
        let Some(decoded) = percent_decode_utf8(raw_inner, false) else {
            return UrlSafetyEvaluation::Rejected;
        };
        if decoded.is_empty() || has_disallowed_host_chars(&decoded) {
            return UrlSafetyEvaluation::Rejected;
        }
        let normalized = decoded.to_ascii_lowercase();
        let Ok(v6) = Ipv6Addr::from_str(&normalized) else {
            return UrlSafetyEvaluation::Rejected;
        };
        return if is_private_ipv6(v6.octets()) {
            UrlSafetyEvaluation::Rejected
        } else {
            UrlSafetyEvaluation::PublicIpLiteral { host: normalized }
        };
    }

    if host_port.contains('[') || host_port.contains(']') {
        return UrlSafetyEvaluation::Rejected;
    }

    let raw_host = match host_port.split_once(':') {
        Some((h, port)) => {
            if !is_valid_port(port) {
                return UrlSafetyEvaluation::Rejected;
            }
            h
        }
        None => host_port,
    };
    if raw_host.is_empty() {
        return UrlSafetyEvaluation::Rejected;
    }

    let Some(decoded) = percent_decode_utf8(raw_host, false) else {
        return UrlSafetyEvaluation::Rejected;
    };
    if decoded.is_empty() || has_disallowed_non_bracketed_host_chars(&decoded) {
        return UrlSafetyEvaluation::Rejected;
    }

    let lowered = decoded.to_lowercase();
    let normalized = lowered.trim_end_matches('.');
    if normalized.is_empty() {
        return UrlSafetyEvaluation::Rejected;
    }

    if ALLOWED_HOSTS.contains(&normalized) {
        return UrlSafetyEvaluation::AllowListed;
    }

    match classify_ip_literal(normalized) {
        IpLiteralClassification::PrivateOrReserved => UrlSafetyEvaluation::Rejected,
        IpLiteralClassification::Public => UrlSafetyEvaluation::PublicIpLiteral {
            host: normalized.to_owned(),
        },
        IpLiteralClassification::NotIpLiteral => UrlSafetyEvaluation::NeedsDns {
            host: normalized.to_owned(),
        },
    }
}

pub fn classify_ip_literal(address: &str) -> IpLiteralClassification {
    if let Some(inner) = address
        .strip_prefix('[')
        .and_then(|rest| rest.strip_suffix(']'))
    {
        return match parse_ipv6_literal(inner) {
            Some(v6) => {
                if is_private_ipv6(v6.octets()) {
                    IpLiteralClassification::PrivateOrReserved
                } else {
                    IpLiteralClassification::Public
                }
            }
            None => IpLiteralClassification::NotIpLiteral,
        };
    }

    if let Ok(v4) = Ipv4Addr::from_str(address) {
        return if is_private_ipv4(v4.octets()) {
            IpLiteralClassification::PrivateOrReserved
        } else {
            IpLiteralClassification::Public
        };
    }

    if let Some(v6) = parse_ipv6_literal(address) {
        return if is_private_ipv6(v6.octets()) {
            IpLiteralClassification::PrivateOrReserved
        } else {
            IpLiteralClassification::Public
        };
    }

    IpLiteralClassification::NotIpLiteral
}

fn parse_ipv6_literal(candidate: &str) -> Option<Ipv6Addr> {
    let addr = match candidate.split_once('%') {
        Some((host, zone)) => {
            if !is_valid_ipv6_zone(zone) {
                return None;
            }
            host
        }
        None => candidate,
    };
    Ipv6Addr::from_str(addr).ok()
}

fn is_valid_ipv6_zone(zone: &str) -> bool {
    !zone.is_empty()
        && !zone.bytes().any(|b| {
            b <= 0x20
                || b == 0x7F
                || matches!(b, b'%' | b'[' | b']' | b'/' | b'\\' | b'?' | b'#' | b'@')
        })
        && !zone.chars().any(|c| c.is_whitespace() || c.is_control())
}

pub fn is_private_or_reserved_ip_bytes(bytes: &[u8]) -> bool {
    match bytes.len() {
        4 => {
            let Ok(v4) = <[u8; 4]>::try_from(bytes) else {
                return true;
            };
            is_private_ipv4(v4)
        }
        16 => {
            let Ok(v6) = <[u8; 16]>::try_from(bytes) else {
                return true;
            };
            is_private_ipv6(v6)
        }
        _ => true,
    }
}

pub fn normalize_url_host(host: &str) -> String {
    let trimmed = host.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    let Some(decoded) = percent_decode_utf8(trimmed, false) else {
        return String::new();
    };
    if has_disallowed_host_chars(&decoded) {
        return String::new();
    }
    let lowered = decoded.to_lowercase();
    lowered.trim_end_matches('.').to_owned()
}

pub fn parse_urlhaus_hosts(text: &str) -> Vec<String> {
    let mut domains = BTreeSet::new();
    for raw_line in text.split(['\n', '\r']) {
        let line = raw_line.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let Some(ws_idx) = line.find(char::is_whitespace) else {
            continue;
        };
        let Some(after_ws) = line.get(ws_idx..) else {
            continue;
        };
        let rest = after_ws.trim_start();
        let token_end = rest
            .find(|c: char| c.is_whitespace() || c == '#')
            .unwrap_or(rest.len());
        let Some(token) = rest.get(..token_end) else {
            continue;
        };
        let normalized = normalize_url_host(token);
        if !normalized.is_empty() {
            domains.insert(normalized);
        }
    }
    domains.into_iter().collect()
}

fn is_private_ipv4(octets: [u8; 4]) -> bool {
    let ip = u32::from_be_bytes(octets);
    RESERVED_IPV4_CIDRS
        .iter()
        .any(|&(network, mask)| (ip & mask) == network)
}

fn is_private_ipv6(bytes: [u8; 16]) -> bool {
    let prefix_12 = &bytes[..12];
    if prefix_12 == [0u8; 12] {
        return true;
    }
    if bytes[..8] == [0u8; 8]
        && bytes[8] == 0xFF
        && bytes[9] == 0xFF
        && bytes[10] == 0
        && bytes[11] == 0
    {
        return true;
    }
    if bytes.starts_with(&[0x00, 0x64, 0xFF, 0x9B, 0x00, 0x01]) {
        return true;
    }
    if bytes.starts_with(&[0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00]) {
        return true;
    }
    if bytes.starts_with(&[0x20, 0x01, 0x00, 0x00]) {
        return true;
    }
    if bytes.starts_with(&[0x20, 0x01, 0x0D, 0xB8]) {
        return true;
    }
    if (bytes[0] & 0xFE) == 0xFC {
        return true;
    }
    if bytes[0] == 0xFE && ((bytes[1] & 0xC0) == 0x80 || (bytes[1] & 0xC0) == 0xC0) {
        return true;
    }
    if bytes[0] == 0xFF {
        return true;
    }

    if bytes[..10] == [0u8; 10] && bytes[10] == 0xFF && bytes[11] == 0xFF {
        return is_private_ipv4([bytes[12], bytes[13], bytes[14], bytes[15]]);
    }
    if prefix_12 == [0x00, 0x64, 0xFF, 0x9B, 0, 0, 0, 0, 0, 0, 0, 0] {
        return is_private_ipv4([bytes[12], bytes[13], bytes[14], bytes[15]]);
    }
    if bytes[0] == 0x20
        && bytes[1] == 0x02
        && is_private_ipv4([bytes[2], bytes[3], bytes[4], bytes[5]])
    {
        return true;
    }
    // Unwrap ISATAP interface identifiers (u-bit cleared or set: 0000:5efe or 0200:5efe).
    if (bytes[8] & 0xFD) == 0
        && bytes[9] == 0
        && bytes[10] == 0x5E
        && bytes[11] == 0xFE
        && is_private_ipv4([bytes[12], bytes[13], bytes[14], bytes[15]])
    {
        return true;
    }

    false
}

fn is_valid_port(port: &str) -> bool {
    port.is_empty() || (port.bytes().all(|b| b.is_ascii_digit()) && port.parse::<u16>().is_ok())
}

fn has_disallowed_host_chars(s: &str) -> bool {
    s.bytes().any(|b| b <= 0x20 || b == 0x7F || b == b'%') || s.chars().any(char::is_whitespace)
}

fn has_disallowed_non_bracketed_host_chars(s: &str) -> bool {
    has_disallowed_host_chars(s)
        || s.bytes()
            .any(|b| matches!(b, b'/' | b'\\' | b'?' | b'#' | b'@' | b':' | b'[' | b']'))
}

pub(crate) fn percent_decode_utf8(input: &str, plus_as_space: bool) -> Option<String> {
    if !input.as_bytes().contains(&b'%') {
        return Some(if plus_as_space && input.as_bytes().contains(&b'+') {
            input.replace('+', " ")
        } else {
            input.to_owned()
        });
    }
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while let Some(&b) = bytes.get(i) {
        if b == b'%' {
            let hi = decode_hex_nibble(*bytes.get(i + 1)?)?;
            let lo = decode_hex_nibble(*bytes.get(i + 2)?)?;
            out.push((hi << 4) | lo);
            i += 3;
        } else if plus_as_space && b == b'+' {
            out.push(b' ');
            i += 1;
        } else {
            out.push(b);
            i += 1;
        }
    }
    String::from_utf8(out).ok()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ipv4_private_and_public_boundaries() {
        let private_addrs = [
            "0.0.0.0",
            "0.0.0.1",
            "0.255.255.255",
            "10.0.0.1",
            "10.255.255.255",
            "100.64.0.0",
            "100.64.0.1",
            "100.127.255.254",
            "100.127.255.255",
            "127.0.0.1",
            "127.255.255.255",
            "169.254.1.1",
            "169.254.169.254",
            "172.16.0.1",
            "172.31.255.255",
            "192.0.0.1",
            "192.0.2.1",
            "192.168.0.1",
            "192.168.255.255",
            "198.18.0.1",
            "198.19.255.254",
            "198.51.100.1",
            "198.51.100.42",
            "203.0.113.1",
            "203.0.113.7",
            "224.0.0.1",
            "239.255.255.255",
            "240.0.0.1",
            "255.255.255.254",
            "255.255.255.255",
        ];
        for addr in private_addrs {
            assert_eq!(
                classify_ip_literal(addr),
                IpLiteralClassification::PrivateOrReserved,
                "{addr} must be private/reserved"
            );
            let parsed = Ipv4Addr::from_str(addr).unwrap();
            assert!(
                is_private_or_reserved_ip_bytes(&parsed.octets()),
                "{addr} bytes must be private/reserved"
            );
        }

        let public_addrs = [
            "1.1.1.1",
            "8.8.8.8",
            "93.184.216.34",
            "100.63.255.255",
            "100.128.0.1",
            "172.15.255.255",
            "172.32.0.1",
            "192.0.1.1",
            "192.0.3.1",
            "198.17.255.255",
            "198.20.0.1",
            "223.255.255.255",
        ];
        for addr in public_addrs {
            assert_eq!(
                classify_ip_literal(addr),
                IpLiteralClassification::Public,
                "{addr} must be public"
            );
            let parsed = Ipv4Addr::from_str(addr).unwrap();
            assert!(
                !is_private_or_reserved_ip_bytes(&parsed.octets()),
                "{addr} bytes must be public"
            );
        }
    }

    #[test]
    fn ipv6_private_unwrapping_and_public_boundaries() {
        let private_addrs = [
            "::",
            "::1",
            "[::1]",
            "::127.0.0.1",
            "::192.168.1.1",
            "::8.8.8.8",
            "::ffff:127.0.0.1",
            "::ffff:192.168.1.1",
            "::ffff:10.0.0.1",
            "::ffff:100.64.0.1",
            "::ffff:0:127.0.0.1",
            "::ffff:0:8.8.8.8",
            "64:ff9b::127.0.0.1",
            "64:ff9b::192.168.1.1",
            "64:ff9b::100.64.0.1",
            "64:ff9b:1::93.184.216.34",
            "64:ff9b:1::1",
            "100::1",
            "2001::1",
            "2001:db8::1",
            "2002:7f00:0001::1",
            "2002:7f00:1::1",
            "2002:c0a8:0101::1",
            "2002:0808:0808::5efe:127.0.0.1",
            "fc00::1",
            "fd00::1",
            "fe80::1",
            "[fe80::1]",
            "fe80::1%eth0",
            "[fe80::1%en0]",
            "fe80::1%12",
            "fe80::abcd:ef01:2345:6789",
            "febf::1",
            "fe80::5efe:8.8.8.8",
            "fec0::1",
            "ff02::1",
            "ff05::2",
            "2001:4860:4860::5efe:127.0.0.1",
            "2001:4860:4860::200:5efe:10.0.0.1",
        ];
        for addr in private_addrs {
            assert_eq!(
                classify_ip_literal(addr),
                IpLiteralClassification::PrivateOrReserved,
                "{addr} must be private/reserved"
            );
            let unbracketed = addr
                .strip_prefix('[')
                .and_then(|s| s.strip_suffix(']'))
                .unwrap_or(addr);
            let bare = unbracketed
                .split_once('%')
                .map_or(unbracketed, |(host, _)| host);
            let parsed = Ipv6Addr::from_str(bare).unwrap();
            assert!(
                is_private_or_reserved_ip_bytes(&parsed.octets()),
                "{addr} bytes must be private/reserved"
            );
        }

        let public_addrs = [
            "2001:4860:4860::8888",
            "2606:4700:4700::1111",
            "[2606:4700:4700::1111]",
            "2606:4700:4700::1111%eth0",
            "[2606:4700:4700::1111%en0]",
            "::ffff:8.8.8.8",
            "64:ff9b::93.184.216.34",
            "2002:0808:0808::1",
            "2001:4860:4860::5efe:8.8.8.8",
        ];
        for addr in public_addrs {
            assert_eq!(
                classify_ip_literal(addr),
                IpLiteralClassification::Public,
                "{addr} must be public"
            );
        }
    }

    #[test]
    fn non_ip_obfuscated_and_fail_closed_byte_lengths() {
        let not_literals = [
            "",
            "example.com",
            "localhost",
            "[127.0.0.1]",
            "[::1",
            "::1]",
            "fe80::1%",
            "[fe80::1%]",
            "fe80::1%eth0%1",
            "fe80::1%eth 0",
            "fe80::1%eth0]",
            "127.0.0.1%eth0",
            " 127.0.0.1 ",
            "2130706433",
            "0x7f000001",
            "0177.0.0.1",
            "127.1",
            "127.0.0.1.",
            "127.0.0.1.5",
            "256.0.0.1",
            "192.168.1.-1",
            "1:2:3:4:5:6:7:8:9",
            "gggg::1",
        ];
        for input in not_literals {
            assert_eq!(
                classify_ip_literal(input),
                IpLiteralClassification::NotIpLiteral,
                "{input:?} must not classify as an IP literal"
            );
        }

        for len in [0usize, 1, 3, 5, 15, 17, 32] {
            let bytes = vec![8u8; len];
            assert!(
                is_private_or_reserved_ip_bytes(&bytes),
                "unexpected byte length {len} must fail closed"
            );
        }
    }

    #[test]
    fn evaluate_url_safety_covers_swift_and_kotlin_vectors() {
        assert_eq!(
            evaluate_url_safety("https://example.com/page"),
            UrlSafetyEvaluation::NeedsDns {
                host: "example.com".to_owned()
            }
        );
        assert_eq!(
            evaluate_url_safety("http://example.com/page"),
            UrlSafetyEvaluation::NeedsDns {
                host: "example.com".to_owned()
            }
        );
        assert_eq!(
            evaluate_url_safety("HTTPS://EXAMPLE.COM:/"),
            UrlSafetyEvaluation::NeedsDns {
                host: "example.com".to_owned()
            }
        );
        assert_eq!(
            evaluate_url_safety("https://BLOCKED-HOST.EXAMPLE./payload"),
            UrlSafetyEvaluation::NeedsDns {
                host: "blocked-host.example".to_owned()
            }
        );
        assert_eq!(
            evaluate_url_safety("https://%62locked-host.example/payload"),
            UrlSafetyEvaluation::NeedsDns {
                host: "blocked-host.example".to_owned()
            }
        );
        assert_eq!(
            evaluate_url_safety("https://%C3%BCber.example/"),
            UrlSafetyEvaluation::NeedsDns {
                host: "über.example".to_owned()
            }
        );
        assert_eq!(
            evaluate_url_safety("http://127.1/"),
            UrlSafetyEvaluation::NeedsDns {
                host: "127.1".to_owned()
            }
        );
        assert_eq!(
            evaluate_url_safety("http://2130706433/"),
            UrlSafetyEvaluation::NeedsDns {
                host: "2130706433".to_owned()
            }
        );
        assert_eq!(
            evaluate_url_safety("http://0177.0.0.1/"),
            UrlSafetyEvaluation::NeedsDns {
                host: "0177.0.0.1".to_owned()
            }
        );
        assert_eq!(
            evaluate_url_safety("http://0x7f000001/"),
            UrlSafetyEvaluation::NeedsDns {
                host: "0x7f000001".to_owned()
            }
        );

        assert_eq!(
            evaluate_url_safety("https://media.giphy.com/media/abc123/giphy.gif"),
            UrlSafetyEvaluation::AllowListed
        );
        assert_eq!(
            evaluate_url_safety("https://i.giphy.com/media/abc123/giphy.gif"),
            UrlSafetyEvaluation::AllowListed
        );
        assert_eq!(
            evaluate_url_safety("https://MEDIA.GIPHY.COM./media/abc/giphy.gif"),
            UrlSafetyEvaluation::AllowListed
        );

        assert_eq!(
            evaluate_url_safety("https://8.8.8.8/"),
            UrlSafetyEvaluation::PublicIpLiteral {
                host: "8.8.8.8".to_owned()
            }
        );
        assert_eq!(
            evaluate_url_safety("https://[2606:4700:4700::1111]/"),
            UrlSafetyEvaluation::PublicIpLiteral {
                host: "2606:4700:4700::1111".to_owned()
            }
        );
        assert_eq!(
            evaluate_url_safety("https://[::ffff:8.8.8.8]:443/"),
            UrlSafetyEvaluation::PublicIpLiteral {
                host: "::ffff:8.8.8.8".to_owned()
            }
        );
        assert_eq!(
            evaluate_url_safety("https://[64:ff9b::93.184.216.34]/"),
            UrlSafetyEvaluation::PublicIpLiteral {
                host: "64:ff9b::93.184.216.34".to_owned()
            }
        );

        let rejected_urls = [
            "ftp://example.com/file",
            "file:///etc/passwd",
            "javascript:alert(1)",
            "https://",
            "https:///path-only",
            "/image.png",
            "//127.0.0.1/x",
            "http://192.168.1.1/admin",
            "http://127.0.0.1:8080/api",
            "http://127.0.0.1./",
            "http://%31%32%37.0.0.1/",
            "http://169.254.169.254/latest/meta-data/",
            "http://10.0.0.1:3000/api",
            "http://[::1]:8080/api",
            "http://[::1]:/",
            "http://[127.0.0.1]/",
            "http://fe80::1/",
            "https://[fe80::1%25en0]/",
            "https://[::ffff:127.0.0.1]/",
            "https://[64:ff9b::127.0.0.1]/",
            "https://[2002:7f00:0001::1]/",
            "https://[2001:4860:4860::5efe:127.0.0.1]/",
            "http://public.example@127.0.0.1/",
            "http://media.giphy.com\\@127.0.0.1/",
            "http://127.0.0.1\\@media.giphy.com/",
            "http://example%ZZ.com/",
            "http://%FF%FE.com/",
            "https://%2562locked-host.example/payload",
            "https://blocked-host.example%00.safe.test/",
            "https://.../path",
            "https://example.com:65536/",
            "https://example.com:+80/",
            "https://example.com:abc/",
            "https://[2606:4700:4700::1111]extra/",
            "https://example.com/has space",
            " https://example.com/",
            "https://media.giphy.com%2F@127.0.0.1/",
            "https://example.com%2Ffoo/",
        ];
        for url in rejected_urls {
            assert_eq!(
                evaluate_url_safety(url),
                UrlSafetyEvaluation::Rejected,
                "{url:?} must be rejected"
            );
        }
    }

    #[test]
    fn normalize_host_and_urlhaus_hosts_parsing() {
        assert_eq!(
            normalize_url_host("  EVIL-EXAMPLE.COM. "),
            "evil-example.com"
        );
        assert_eq!(normalize_url_host("MIXED.CASE.BAD.."), "mixed.case.bad");
        assert_eq!(
            normalize_url_host("%65vil-example.com."),
            "evil-example.com"
        );
        assert_eq!(normalize_url_host("%C3%BCber.example."), "über.example");
        assert_eq!(normalize_url_host("..."), "");
        assert_eq!(normalize_url_host(""), "");
        assert_eq!(normalize_url_host("   "), "");
        assert_eq!(normalize_url_host("example%ZZ.com"), "");
        assert_eq!(normalize_url_host("%FF%FE.com"), "");
        assert_eq!(normalize_url_host("%2562locked.example"), "");
        assert_eq!(normalize_url_host("blocked.example%00.safe"), "");
        assert_eq!(normalize_url_host("%20evil.com"), "");
        assert_eq!(normalize_url_host("a\u{00A0}."), "");

        let hosts_text = concat!(
            "# comment\r\n",
            "0.0.0.0   EVIL-EXAMPLE.COM.  \r\n",
            "127.0.0.1\tMixed.Case.Bad. # inline\r\n",
            "0.0.0.0 evil-example.com\n",
            "0.0.0.0 # only comment\n",
            "0.0.0.0 ...\n",
            "0.0.0.0\r\n",
        );
        assert_eq!(
            parse_urlhaus_hosts(hosts_text),
            vec!["evil-example.com".to_owned(), "mixed.case.bad".to_owned()]
        );

        let sample_urlhaus = concat!(
            "# Title: Online Malicious Hosts Blocklist\r\n",
            "# Source: https://urlhaus.abuse.ch/api/\r\n",
            "\r\n",
            "0.0.0.0 z-host.example\n",
            "0.0.0.0 0022a601.pphost.net\n",
            "0.0.0.0 0022A601.PPHOST.NET.\n",
            "0.0.0.0 %61lpha.example # comment\r\n",
            "0.0.0.0 bad%ZZ.example\n",
            "127.0.0.1 beta.example\n",
        );
        let parsed = parse_urlhaus_hosts(sample_urlhaus);
        assert_eq!(
            parsed,
            vec![
                "0022a601.pphost.net".to_owned(),
                "alpha.example".to_owned(),
                "beta.example".to_owned(),
                "z-host.example".to_owned(),
            ]
        );
        assert!(parsed.windows(2).all(|w| w[0] < w[1]));
    }
}
