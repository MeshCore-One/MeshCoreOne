use meshcore::protocol_limits::MAX_DEFAULT_FLOOD_SCOPE_NAME_BYTES;
use meshcore::{ContactType, decode_hex, encode_hex_upper, hashtag_channel_secret};

use crate::grapheme::graphemes;
use crate::identity::{format_uuid_upper, parse_uuid};
use crate::url_safety::percent_decode_utf8;

const SCHEME: &str = "meshcore";
const SCHEME_SEPARATOR: &str = "://";
const CHANNEL_SECRET_SIZE: usize = 16;
const PUBLIC_KEY_SIZE: usize = 32;
const MIN_LATITUDE: f64 = -90.0;
const MAX_LATITUDE: f64 = 90.0;
const MIN_LONGITUDE: f64 = -180.0;
const MAX_LONGITUDE: f64 = 180.0;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParsedChannelUrl {
    pub name: String,
    pub secret: Vec<u8>,
    pub region_scope: Option<String>,
    pub has_hashtag_secret_mismatch: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParsedContactUrl {
    pub name: String,
    pub public_key: Vec<u8>,
    pub contact_type: u8,
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct ParsedMapUrl {
    pub latitude: f64,
    pub longitude: f64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum ParsedSendMessageKind {
    Contact,
    Channel,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParsedSendMessageUrl {
    pub kind: ParsedSendMessageKind,
    pub target_id: String,
    pub text: String,
    pub target_label: Option<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ParsedSendAdvertUrl {
    pub flood: bool,
}

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum ParsedMeshCoreUrl {
    Channel {
        name: String,
        secret: Vec<u8>,
        region_scope: Option<String>,
        has_hashtag_secret_mismatch: bool,
    },
    Contact {
        name: String,
        public_key: Vec<u8>,
        contact_type: u8,
    },
    Map {
        latitude: f64,
        longitude: f64,
    },
    SendMessage {
        kind: ParsedSendMessageKind,
        target_id: String,
        text: String,
        target_label: Option<String>,
    },
    SendAdvert {
        flood: bool,
    },
}

struct ParsedUrl<'a> {
    host: &'a str,
    path: &'a str,
    raw_query: Option<&'a str>,
}

fn parse_url(input: &str) -> Option<ParsedUrl<'_>> {
    let scheme_split = input.find(SCHEME_SEPARATOR)?;
    if scheme_split == 0 || input.get(..scheme_split)? != SCHEME {
        return None;
    }
    let after_scheme = input.get(scheme_split + SCHEME_SEPARATOR.len()..)?;
    let before_fragment = match after_scheme.find('#') {
        Some(idx) => after_scheme.get(..idx)?,
        None => after_scheme,
    };
    let (before_query, raw_query) = match before_fragment.find('?') {
        Some(idx) => (
            before_fragment.get(..idx)?,
            Some(before_fragment.get(idx + 1..)?),
        ),
        None => (before_fragment, None),
    };
    let (host, path) = match before_query.find('/') {
        Some(idx) => (before_query.get(..idx)?, before_query.get(idx..)?),
        None => (before_query, ""),
    };
    if host.is_empty() || host.contains('\\') || path.contains('\\') {
        return None;
    }
    Some(ParsedUrl {
        host,
        path,
        raw_query,
    })
}

fn decode_query_items(raw_query: &str, plus_as_space: bool) -> Option<Vec<(String, String)>> {
    let mut items = Vec::new();
    for pair in raw_query.split('&') {
        let (raw_key, raw_value) = match pair.split_once('=') {
            Some((k, v)) => (k, v),
            None => (pair, ""),
        };
        let key = percent_decode_utf8(raw_key, false)?;
        let value = percent_decode_utf8(raw_value, plus_as_space)?;
        items.push((key, value));
    }
    Some(items)
}

fn first_value<'a>(items: &'a [(String, String)], name: &str) -> Option<&'a str> {
    items
        .iter()
        .find(|(k, _)| k == name)
        .map(|(_, v)| v.as_str())
}

fn percent_encode_query_value(value: &str) -> String {
    const HEX: &[u8; 16] = b"0123456789ABCDEF";
    let mut out = String::with_capacity(value.len());
    for &byte in value.as_bytes() {
        let is_literal = byte.is_ascii_alphanumeric()
            || matches!(
                byte,
                b'!' | b'$'
                    | b'\''
                    | b'('
                    | b')'
                    | b'*'
                    | b','
                    | b'-'
                    | b'.'
                    | b'/'
                    | b':'
                    | b';'
                    | b'?'
                    | b'@'
                    | b'_'
                    | b'~'
            );
        if is_literal {
            out.push(byte as char);
        } else {
            out.push('%');
            out.push(HEX[(byte >> 4) as usize] as char);
            out.push(HEX[(byte & 0x0F) as usize] as char);
        }
    }
    out
}

fn is_valid_hashtag_name(body: &str) -> bool {
    let mut bytes = body.bytes();
    let Some(first) = bytes.next() else {
        return false;
    };
    if !first.is_ascii_alphanumeric() {
        return false;
    }
    bytes.all(|b| b.is_ascii_alphanumeric() || b == b'-')
}

fn is_decimal_degree(value: &str) -> bool {
    let rest = value.strip_prefix('-').unwrap_or(value);
    let (int_part, frac_part) = match rest.split_once('.') {
        Some((i, f)) => (i, Some(f)),
        None => (rest, None),
    };
    if !(1..=3).contains(&int_part.len()) || !int_part.bytes().all(|b| b.is_ascii_digit()) {
        return false;
    }
    match frac_part {
        Some(f) => !f.is_empty() && f.bytes().all(|b| b.is_ascii_digit()),
        None => true,
    }
}

fn utf8_grapheme_prefix(text: &str, max_bytes: usize) -> &str {
    let mut byte_count = 0usize;
    for g in graphemes(text) {
        let next = byte_count.saturating_add(g.len());
        if next > max_bytes {
            break;
        }
        byte_count = next;
    }
    text.get(..byte_count).unwrap_or("")
}

pub fn normalize_region_scope(value: Option<&str>) -> Option<String> {
    let trimmed = value?.trim();
    if trimmed.is_empty() {
        return None;
    }
    let capped = utf8_grapheme_prefix(trimmed, MAX_DEFAULT_FLOOD_SCOPE_NAME_BYTES).trim_end();
    (!capped.is_empty()).then(|| capped.to_owned())
}

pub fn has_hashtag_secret_mismatch(name: &str, secret: &[u8]) -> bool {
    let Some(body) = name.strip_prefix('#') else {
        return false;
    };
    if !is_valid_hashtag_name(body) {
        return false;
    }
    let normalized = format!("#{}", body.to_ascii_lowercase());
    secret != hashtag_channel_secret(&normalized).as_slice()
}

pub fn parse_meshcore_url(input: &str) -> Option<ParsedMeshCoreUrl> {
    let url = parse_url(input)?;
    match url.host {
        "channel" => {
            let parsed = parse_channel_url_parts(&url)?;
            Some(ParsedMeshCoreUrl::Channel {
                name: parsed.name,
                secret: parsed.secret,
                region_scope: parsed.region_scope,
                has_hashtag_secret_mismatch: parsed.has_hashtag_secret_mismatch,
            })
        }
        "contact" => {
            let parsed = parse_contact_url_parts(&url)?;
            Some(ParsedMeshCoreUrl::Contact {
                name: parsed.name,
                public_key: parsed.public_key,
                contact_type: parsed.contact_type,
            })
        }
        "map" => {
            let parsed = parse_map_url_parts(&url)?;
            Some(ParsedMeshCoreUrl::Map {
                latitude: parsed.latitude,
                longitude: parsed.longitude,
            })
        }
        "send" => {
            let parsed = parse_send_message_url_parts(&url)?;
            Some(ParsedMeshCoreUrl::SendMessage {
                kind: parsed.kind,
                target_id: parsed.target_id,
                text: parsed.text,
                target_label: parsed.target_label,
            })
        }
        "advert" => {
            let parsed = parse_send_advert_url_parts(&url)?;
            Some(ParsedMeshCoreUrl::SendAdvert {
                flood: parsed.flood,
            })
        }
        _ => None,
    }
}

pub fn parse_channel_url(input: &str) -> Option<ParsedChannelUrl> {
    parse_channel_url_parts(&parse_url(input)?)
}

fn parse_channel_url_parts(url: &ParsedUrl<'_>) -> Option<ParsedChannelUrl> {
    if url.host != "channel" || url.path != "/add" {
        return None;
    }
    let query = decode_query_items(url.raw_query?, true)?;
    let name = first_value(&query, "name").unwrap_or("");
    if name.is_empty() {
        return None;
    }
    let region_scope = normalize_region_scope(first_value(&query, "region_scope"));
    if let Some(secret_raw) = first_value(&query, "secret")
        && !secret_raw.is_empty()
    {
        let secret = decode_hex(secret_raw).ok()?;
        if secret.len() != CHANNEL_SECRET_SIZE {
            return None;
        }
        let has_hashtag_secret_mismatch = has_hashtag_secret_mismatch(name, &secret);
        return Some(ParsedChannelUrl {
            name: name.to_owned(),
            secret,
            region_scope,
            has_hashtag_secret_mismatch,
        });
    }
    let body = name.strip_prefix('#')?;
    if !is_valid_hashtag_name(body) {
        return None;
    }
    let normalized_name = format!("#{}", body.to_ascii_lowercase());
    let secret = hashtag_channel_secret(&normalized_name).to_vec();
    Some(ParsedChannelUrl {
        name: normalized_name,
        secret,
        region_scope,
        has_hashtag_secret_mismatch: false,
    })
}

pub fn parse_contact_url(input: &str) -> Option<ParsedContactUrl> {
    parse_contact_url_parts(&parse_url(input)?)
}

fn parse_contact_url_parts(url: &ParsedUrl<'_>) -> Option<ParsedContactUrl> {
    if url.host != "contact" || url.path != "/add" {
        return None;
    }
    let query = decode_query_items(url.raw_query?, true)?;
    let name = first_value(&query, "name").unwrap_or("");
    let public_key_hex = first_value(&query, "public_key").unwrap_or("");
    if name.is_empty() {
        return None;
    }
    let public_key = decode_hex(public_key_hex).ok()?;
    if public_key.len() != PUBLIC_KEY_SIZE {
        return None;
    }
    let contact_type = first_value(&query, "type")
        .and_then(|v| v.parse::<u8>().ok())
        .and_then(ContactType::from_known_byte)
        .unwrap_or(ContactType::Chat)
        .as_byte();
    Some(ParsedContactUrl {
        name: name.to_owned(),
        public_key,
        contact_type,
    })
}

pub fn parse_map_url(input: &str) -> Option<ParsedMapUrl> {
    parse_map_url_parts(&parse_url(input)?)
}

fn parse_map_url_parts(url: &ParsedUrl<'_>) -> Option<ParsedMapUrl> {
    if url.host != "map" {
        return None;
    }
    let query = decode_query_items(url.raw_query?, false)?;
    let lat_raw = first_value(&query, "lat")?;
    let lon_raw = first_value(&query, "lon")?;
    if !is_decimal_degree(lat_raw) || !is_decimal_degree(lon_raw) {
        return None;
    }
    let latitude = lat_raw.parse::<f64>().ok()?;
    let longitude = lon_raw.parse::<f64>().ok()?;
    if !latitude.is_finite()
        || !longitude.is_finite()
        || !(MIN_LATITUDE..=MAX_LATITUDE).contains(&latitude)
        || !(MIN_LONGITUDE..=MAX_LONGITUDE).contains(&longitude)
    {
        return None;
    }
    Some(ParsedMapUrl {
        latitude,
        longitude,
    })
}

pub fn parse_send_message_url(input: &str) -> Option<ParsedSendMessageUrl> {
    parse_send_message_url_parts(&parse_url(input)?)
}

fn parse_send_message_url_parts(url: &ParsedUrl<'_>) -> Option<ParsedSendMessageUrl> {
    if url.host != "send" {
        return None;
    }
    let query = decode_query_items(url.raw_query?, false)?;
    let kind_raw = first_value(&query, "kind")?;
    let kind = if kind_raw.eq_ignore_ascii_case("contact") {
        ParsedSendMessageKind::Contact
    } else if kind_raw.eq_ignore_ascii_case("channel") {
        ParsedSendMessageKind::Channel
    } else {
        return None;
    };
    let name = first_value(&query, "name").filter(|s| !s.is_empty());
    let raw_id = first_value(&query, "id").filter(|s| !s.is_empty());
    let target_id = if let Some(id) = raw_id {
        match parse_uuid(id) {
            Some(uuid_bytes) => format_uuid_upper(&uuid_bytes),
            None => id.to_owned(),
        }
    } else {
        name?.to_owned()
    };
    let text = first_value(&query, "text")
        .filter(|s| !s.is_empty())?
        .to_owned();
    Some(ParsedSendMessageUrl {
        kind,
        target_id,
        text,
        target_label: name.map(str::to_owned),
    })
}

pub fn parse_send_advert_url(input: &str) -> Option<ParsedSendAdvertUrl> {
    parse_send_advert_url_parts(&parse_url(input)?)
}

fn parse_send_advert_url_parts(url: &ParsedUrl<'_>) -> Option<ParsedSendAdvertUrl> {
    if url.host != "advert" || (!url.path.is_empty() && url.path != "/") {
        return None;
    }
    let query = match url.raw_query {
        Some(raw) => decode_query_items(raw, false)?,
        None => Vec::new(),
    };
    let flood = match first_value(&query, "reach") {
        None | Some("") => false,
        Some(r) if r.eq_ignore_ascii_case("zerohop") => false,
        Some(r) if r.eq_ignore_ascii_case("flood") => true,
        Some(_) => return None,
    };
    Some(ParsedSendAdvertUrl { flood })
}

pub fn export_contact_uri(name: &str, public_key: &[u8], contact_type: u8) -> String {
    format!(
        "{SCHEME}://contact/add?name={}&public_key={}&type={contact_type}",
        percent_encode_query_value(name),
        encode_hex_upper(public_key),
    )
}

pub fn export_channel_uri(name: &str, secret: &[u8], region_scope: Option<&str>) -> String {
    let mut uri = format!(
        "{SCHEME}://channel/add?name={}&secret={}",
        percent_encode_query_value(name),
        encode_hex_upper(secret),
    );
    if let Some(region) = region_scope.filter(|r| !r.is_empty()) {
        uri.push_str("&region_scope=");
        uri.push_str(&percent_encode_query_value(region));
    }
    uri
}

#[cfg(test)]
mod tests {
    use super::*;

    const VALID_KEY_HEX: &str = "A1432C142E1615EAB6414856F58C90CD61E7C5901650142E5EFE4D2F1332654D";
    const OTHER_KEY_HEX: &str = "BCBCBCBCBCBCBCBCBCBCBCBCBCBCBCBCBCBCBCBCBCBCBCBCBCBCBCBCBCBCBCBC";
    const PRIVATE_SECRET_HEX: &str = "00112233445566778899AABBCCDDEEFF";
    const PUBLIC_SECRET_HEX: &str = "8b3387e9c5cdea6ac9e5edbaa115cd72";
    const GOLDEN_TEST_HASH_HEX: &str = "9cd8fcf22a47333b591d96a2b848b73f";
    const GOLDEN_MESH_TESTING2_HASH_HEX: &str = "3166d5bf610457faeb2b1ee5dc48fe2b";

    fn valid_key() -> Vec<u8> {
        decode_hex(VALID_KEY_HEX).expect("valid key hex")
    }

    fn private_secret() -> Vec<u8> {
        decode_hex(PRIVATE_SECRET_HEX).expect("valid secret hex")
    }

    fn round_trip_contact(name: &str, contact_type: u8) -> ParsedContactUrl {
        let uri = export_contact_uri(name, &valid_key(), contact_type);
        parse_contact_url(&uri).unwrap_or_else(|| panic!("round-trip failed for name: {name}"))
    }

    #[test]
    fn parse_contact_url_falls_back_to_chat_for_out_of_range_and_unknown_types() {
        for raw_type in ["0", "5", "255", "300", "-1", "abc"] {
            let url = format!(
                "meshcore://contact/add?name=Node&public_key={VALID_KEY_HEX}&type={raw_type}"
            );
            let parsed = parse_contact_url(&url).expect("should parse");
            assert_eq!(parsed.name, "Node");
            assert_eq!(parsed.contact_type, ContactType::Chat.as_byte());
        }
    }

    #[test]
    fn parse_contact_url_maps_type_2_to_repeater_and_round_trips_all_known_types() {
        let url = format!("meshcore://contact/add?name=Node&public_key={VALID_KEY_HEX}&type=2");
        assert_eq!(
            parse_contact_url(&url).expect("should parse").contact_type,
            ContactType::Repeater.as_byte()
        );
        for contact_type in 1..=4 {
            assert_eq!(
                round_trip_contact("Node", contact_type).contact_type,
                contact_type
            );
        }
    }

    #[test]
    fn contact_name_injection_cannot_override_declared_key_or_type() {
        let spoof_name = format!("Alice&public_key={OTHER_KEY_HEX}&type=3");
        let declared_key = valid_key();
        let uri = export_contact_uri(&spoof_name, &declared_key, ContactType::Chat.as_byte());
        let parsed = parse_contact_url(&uri).expect("should parse");
        assert_eq!(parsed.public_key, declared_key);
        assert_eq!(parsed.contact_type, ContactType::Chat.as_byte());
        assert_eq!(parsed.name, spoof_name);
    }

    #[test]
    fn contact_names_with_special_plus_spaces_colons_and_unicode_round_trip() {
        for name in [
            "a & b",
            "a=b",
            "key & value = pair",
            "100% sure?",
            "a#b",
            "C++ dev",
            "Field Base",
            "12:30 rally point",
            "Café au lait",
            "北京",
        ] {
            assert_eq!(round_trip_contact(name, 1).name, name);
        }
    }

    #[test]
    fn contact_plus_semantics_and_duplicate_name_first_wins() {
        let plus_space = format!(
            "meshcore://contact/add?name=Example+Repeater&public_key={VALID_KEY_HEX}&type=2"
        );
        let parsed = parse_contact_url(&plus_space).expect("should parse");
        assert_eq!(parsed.name, "Example Repeater");
        assert_eq!(parsed.contact_type, 2);

        let raw_plus = format!("meshcore://contact/add?name=C++&public_key={VALID_KEY_HEX}&type=1");
        assert_eq!(
            parse_contact_url(&raw_plus).expect("should parse").name,
            "C  "
        );

        let encoded_plus =
            format!("meshcore://contact/add?name=C%2B%2B&public_key={VALID_KEY_HEX}&type=1#card");
        assert_eq!(
            parse_contact_url(&encoded_plus).expect("should parse").name,
            "C++"
        );

        let dup = format!(
            "meshcore://contact/add?name=First&name=Second&public_key={VALID_KEY_HEX}&type=1"
        );
        assert_eq!(parse_contact_url(&dup).expect("should parse").name, "First");
    }

    #[test]
    fn contact_rejects_wrong_public_key_length() {
        assert!(
            parse_contact_url(&format!(
                "meshcore://contact/add?name=Node&public_key={PRIVATE_SECRET_HEX}"
            ))
            .is_none()
        );
    }

    #[test]
    fn channel_explicit_secret_and_plus_space_decoding() {
        let url = format!("meshcore://channel/add?name=Ops&secret={PRIVATE_SECRET_HEX}");
        let parsed = parse_channel_url(&url).expect("should parse");
        assert_eq!(parsed.name, "Ops");
        assert_eq!(parsed.secret, private_secret());
        assert_eq!(parsed.region_scope, None);

        let plus_url = format!("meshcore://channel/add?name=Ops+Base&secret={PRIVATE_SECRET_HEX}");
        assert_eq!(
            parse_channel_url(&plus_url).expect("should parse").name,
            "Ops Base"
        );

        let public_url = format!("meshcore://channel/add?name=Public&secret={PUBLIC_SECRET_HEX}");
        let public = parse_channel_url(&public_url).expect("should parse");
        assert_eq!(public.name, "Public");
        assert_eq!(public.secret, decode_hex(PUBLIC_SECRET_HEX).expect("valid"));
        assert_ne!(public.secret, hashtag_channel_secret("Public").to_vec());
    }

    #[test]
    fn channel_secretless_hashtag_derivation_and_normalization() {
        for (name, hex) in [
            ("#test", GOLDEN_TEST_HASH_HEX),
            ("#mesh-testing2", GOLDEN_MESH_TESTING2_HASH_HEX),
        ] {
            let url = format!(
                "meshcore://channel/add?name={}",
                percent_encode_query_value(name)
            );
            let parsed = parse_channel_url(&url).expect("should parse");
            assert_eq!(parsed.name, name);
            assert_eq!(parsed.secret, decode_hex(hex).expect("valid"));
            assert_eq!(parsed.secret, hashtag_channel_secret(name).to_vec());
        }

        let upper = parse_channel_url("meshcore://channel/add?name=%23Test").expect("should parse");
        assert_eq!(upper.name, "#test");
        assert_eq!(
            upper.secret,
            decode_hex(GOLDEN_TEST_HASH_HEX).expect("valid")
        );

        let empty_secret =
            parse_channel_url("meshcore://channel/add?name=%23test&secret=").expect("should parse");
        assert_eq!(empty_secret.name, "#test");
        assert_eq!(
            empty_secret.secret,
            hashtag_channel_secret("#test").to_vec()
        );
    }

    #[test]
    fn channel_explicit_secret_wins_for_hashtag_name_and_mismatch_flag() {
        let url = format!("meshcore://channel/add?name=%23test&secret={PRIVATE_SECRET_HEX}");
        let parsed = parse_channel_url(&url).expect("should parse");
        assert_eq!(parsed.name, "#test");
        assert_eq!(parsed.secret, private_secret());
        assert!(has_hashtag_secret_mismatch("#test", &private_secret()));
        assert!(!has_hashtag_secret_mismatch(
            "#test",
            &hashtag_channel_secret("#test")
        ));
        assert!(!has_hashtag_secret_mismatch("Ops", &private_secret()));
        assert!(!has_hashtag_secret_mismatch("#-bad", &private_secret()));
    }

    #[test]
    fn channel_rejects_invalid_names_and_secrets() {
        for url in [
            format!("meshcore://channel/add?name=&secret={PRIVATE_SECRET_HEX}"),
            "meshcore://channel/add?name=Ops&secret=0011".to_owned(),
            format!("meshcore://channel/add?name=Ops&secret={VALID_KEY_HEX}"),
            "meshcore://channel/add?name=Ops".to_owned(),
            "meshcore://channel/add?name=test".to_owned(),
            "meshcore://channel/add?name=Ops&secret=".to_owned(),
            "meshcore://channel/add?name=%23".to_owned(),
            "meshcore://channel/add?name=%23-bad".to_owned(),
            "meshcore://channel/add?name=%23has_underscore".to_owned(),
            "meshcore://channel/add?name=%23has%20space".to_owned(),
            "meshcore://channel/add?name=%23test&secret=ZZ".to_owned(),
            "meshcore://channel/add?name=%23test&secret=AABB".to_owned(),
            "meshcore://channel/add?name=%23test&secret=00112233445566778899AABBCCDDEE".to_owned(),
        ] {
            assert!(parse_channel_url(&url).is_none(), "expected None for {url}");
        }
    }

    #[test]
    fn channel_region_scope_trimming_capping_and_injection() {
        let with_scope = parse_channel_url(
            "meshcore://channel/add?name=%23mesh-testing2&region_scope=testregion",
        )
        .expect("should parse");
        assert_eq!(with_scope.region_scope.as_deref(), Some("testregion"));
        assert_eq!(
            with_scope.secret,
            decode_hex(GOLDEN_MESH_TESTING2_HASH_HEX).expect("valid")
        );

        for suffix in ["", "&region_scope=", "&region_scope=%20%20"] {
            let url =
                format!("meshcore://channel/add?name=Ops&secret={PRIVATE_SECRET_HEX}{suffix}");
            assert_eq!(
                parse_channel_url(&url).expect("should parse").region_scope,
                None
            );
        }

        let long_name = "a".repeat(MAX_DEFAULT_FLOOD_SCOPE_NAME_BYTES + 10);
        let capped_url = format!(
            "meshcore://channel/add?name=Ops&secret={PRIVATE_SECRET_HEX}&region_scope=%20{long_name}%20"
        );
        assert_eq!(
            parse_channel_url(&capped_url)
                .expect("should parse")
                .region_scope
                .as_deref(),
            Some("a".repeat(MAX_DEFAULT_FLOOD_SCOPE_NAME_BYTES).as_str())
        );

        let emoji_prefix = format!("{}😀", "a".repeat(MAX_DEFAULT_FLOOD_SCOPE_NAME_BYTES - 1));
        assert_eq!(
            normalize_region_scope(Some(&emoji_prefix)).as_deref(),
            Some("a".repeat(MAX_DEFAULT_FLOOD_SCOPE_NAME_BYTES - 1).as_str())
        );

        let trailing_ws_at_boundary =
            format!("{}\n x", "a".repeat(MAX_DEFAULT_FLOOD_SCOPE_NAME_BYTES - 1));
        let expected_trimmed = "a".repeat(MAX_DEFAULT_FLOOD_SCOPE_NAME_BYTES - 1);
        let normalized =
            normalize_region_scope(Some(&trailing_ws_at_boundary)).expect("should normalize");
        assert_eq!(normalized, expected_trimmed);
        assert_eq!(normalized.trim(), normalized);
        assert_eq!(normalize_region_scope(Some(&normalized)), Some(normalized));

        let spoof_name = "Ops&region_scope=injected";
        let spoof_url = format!(
            "meshcore://channel/add?name={}&secret={PRIVATE_SECRET_HEX}&region_scope=real",
            percent_encode_query_value(spoof_name)
        );
        let parsed = parse_channel_url(&spoof_url).expect("should parse");
        assert_eq!(parsed.name, spoof_name);
        assert_eq!(parsed.region_scope.as_deref(), Some("real"));
    }

    #[test]
    fn channel_export_round_trip_and_hashtag_secret_inclusion() {
        let secret = private_secret();
        let uri = export_channel_uri("C++ & #1", &secret, Some("testregion"));
        let parsed = parse_channel_url(&uri).expect("should parse");
        assert_eq!(parsed.name, "C++ & #1");
        assert_eq!(parsed.secret, secret);
        assert_eq!(parsed.region_scope.as_deref(), Some("testregion"));

        let no_scope = export_channel_uri("Ops", &secret, None);
        assert!(!no_scope.contains("region_scope"));
        assert_eq!(
            parse_channel_url(&no_scope)
                .expect("should parse")
                .region_scope,
            None
        );

        let empty_scope = export_channel_uri("Ops", &secret, Some(""));
        assert!(!empty_scope.contains("region_scope"));

        let hashtag_secret = hashtag_channel_secret("#mesh-testing2");
        let hashtag_uri = export_channel_uri("#mesh-testing2", &hashtag_secret, Some("testregion"));
        assert!(hashtag_uri.contains("secret="));
        let hashtag_parsed = parse_channel_url(&hashtag_uri).expect("should parse");
        assert_eq!(hashtag_parsed.name, "#mesh-testing2");
        assert_eq!(hashtag_parsed.secret, hashtag_secret.to_vec());
        assert_eq!(hashtag_parsed.region_scope.as_deref(), Some("testregion"));
    }

    #[test]
    fn parse_map_url_valid_and_invalid_cases() {
        let parsed =
            parse_map_url("meshcore://map?lat=37.334900&lon=-122.009020").expect("should parse");
        assert!((parsed.latitude - 37.3349).abs() < 1e-6);
        assert!((parsed.longitude - (-122.00902)).abs() < 1e-6);

        let fragment = parse_map_url("meshcore://map?lat=37.334900&lon=-122.009020#pin")
            .expect("should parse");
        assert!((fragment.latitude - 37.3349).abs() < 1e-6);
        assert!((fragment.longitude - (-122.00902)).abs() < 1e-6);

        for invalid in [
            "meshcore://map?lat=37.0",
            "meshcore://map?lon=-122.0",
            "meshcore://map",
            "meshcore://map?lat=91.0&lon=0.0",
            "meshcore://map?lat=0.0&lon=181.0",
            "meshcore://map?lat=-90.001&lon=0.0",
            "meshcore://contact?lat=10.0&lon=10.0",
            "meshcore://channel/add?lat=10.0&lon=10.0",
            "meshcore://map?lat=nan&lon=0.0",
            "meshcore://map?lat=0.0&lon=inf",
            "meshcore://map?lat=0x1p4&lon=0.0",
            "meshcore://map?lat=1%&lon=2",
            "meshcore://map?lat=1%ZZ&lon=2",
            "meshcore://user@map?lat=1.0&lon=2.0",
            "meshcore://map:80?lat=1.0&lon=2.0",
            "meshcore://map\\x?lat=1.0&lon=2.0",
            " meshcore://map?lat=1.0&lon=2.0",
            "meshcore://Map?lat=1.0&lon=2.0",
            "MESHCORE://map?lat=1.0&lon=2.0",
        ] {
            assert!(
                parse_map_url(invalid).is_none(),
                "expected None for {invalid}"
            );
        }
    }

    #[test]
    fn parse_send_message_and_advert_urls() {
        let send = parse_send_message_url(
            "meshcore://send?kind=contact&id=a0000000-0000-0000-0000-000000000001&text=hello",
        )
        .expect("should parse");
        assert_eq!(send.kind, ParsedSendMessageKind::Contact);
        assert_eq!(send.target_id, "A0000000-0000-0000-0000-000000000001");
        assert_eq!(send.text, "hello");
        assert_eq!(send.target_label, None);

        let by_name =
            parse_send_message_url("meshcore://send?kind=contact&name=Alice&text=hello+world#tail")
                .expect("should parse");
        assert_eq!(by_name.target_id, "Alice");
        assert_eq!(by_name.target_label.as_deref(), Some("Alice"));
        assert_eq!(by_name.text, "hello+world");

        let composite = "11111111-1111-1111-1111-111111111111/contact/abcd";
        let by_composite = parse_send_message_url(&format!(
            "meshcore://send?kind=contact&id={composite}&text=hello"
        ))
        .expect("should parse");
        assert_eq!(by_composite.target_id, composite);

        for invalid in [
            "meshcore://send?kind=contact&id=A0000000-0000-0000-0000-000000000001",
            "meshcore://send?kind=channel&text=hi",
            "meshcore://send?kind=room&id=A0000000-0000-0000-0000-000000000001&text=hi",
            "meshcore://send?kind=contact&id=A0000000-0000-0000-0000-000000000001&text=",
        ] {
            assert!(
                parse_send_message_url(invalid).is_none(),
                "expected None for {invalid}"
            );
        }

        assert_eq!(
            parse_send_advert_url("meshcore://advert"),
            Some(ParsedSendAdvertUrl { flood: false })
        );
        assert_eq!(
            parse_send_advert_url("meshcore://advert/"),
            Some(ParsedSendAdvertUrl { flood: false })
        );
        assert_eq!(
            parse_send_advert_url("meshcore://advert?reach=zeroHop"),
            Some(ParsedSendAdvertUrl { flood: false })
        );
        assert_eq!(
            parse_send_advert_url("meshcore://advert?reach=flood"),
            Some(ParsedSendAdvertUrl { flood: true })
        );
        assert!(parse_send_advert_url("meshcore://advert?reach=mesh").is_none());
        assert!(parse_send_advert_url("meshcore://advert/extra").is_none());
        assert!(parse_send_advert_url("meshcore://advert?bad=%ZZ").is_none());
    }

    #[test]
    fn fragment_and_malformed_percent_encoding() {
        let channel = parse_channel_url(&format!(
            "meshcore://channel/add?name=a%23b&secret={PRIVATE_SECRET_HEX}#note"
        ))
        .expect("should parse");
        assert_eq!(channel.name, "a#b");
        assert_eq!(channel.secret, private_secret());

        assert!(
            parse_contact_url(&format!(
                "meshcore://contact/add?name=A%2&public_key={VALID_KEY_HEX}"
            ))
            .is_none()
        );
    }

    #[test]
    fn parse_meshcore_url_dispatches_all_five_routes_and_precomputes_mismatch() {
        let mismatched_channel = parse_meshcore_url(&format!(
            "meshcore://channel/add?name=%23test&secret={PRIVATE_SECRET_HEX}&region_scope=west"
        ));
        assert_eq!(
            mismatched_channel,
            Some(ParsedMeshCoreUrl::Channel {
                name: "#test".to_owned(),
                secret: private_secret(),
                region_scope: Some("west".to_owned()),
                has_hashtag_secret_mismatch: true,
            })
        );

        let matching_hashtag =
            parse_meshcore_url("meshcore://channel/add?name=%23Test").expect("should parse");
        assert_eq!(
            matching_hashtag,
            ParsedMeshCoreUrl::Channel {
                name: "#test".to_owned(),
                secret: hashtag_channel_secret("#test").to_vec(),
                region_scope: None,
                has_hashtag_secret_mismatch: false,
            }
        );

        let private_non_hashtag = parse_meshcore_url(&format!(
            "meshcore://channel/add?name=Ops&secret={PRIVATE_SECRET_HEX}"
        ));
        assert_eq!(
            private_non_hashtag,
            Some(ParsedMeshCoreUrl::Channel {
                name: "Ops".to_owned(),
                secret: private_secret(),
                region_scope: None,
                has_hashtag_secret_mismatch: false,
            })
        );

        let contact = parse_meshcore_url(&format!(
            "meshcore://contact/add?name=Relay&public_key={VALID_KEY_HEX}&type=2"
        ));
        assert_eq!(
            contact,
            Some(ParsedMeshCoreUrl::Contact {
                name: "Relay".to_owned(),
                public_key: valid_key(),
                contact_type: ContactType::Repeater.as_byte(),
            })
        );

        let map = parse_meshcore_url("meshcore://map?lat=37.334900&lon=-122.009020");
        assert_eq!(
            map,
            Some(ParsedMeshCoreUrl::Map {
                latitude: 37.3349,
                longitude: -122.00902,
            })
        );

        let send_contact = parse_meshcore_url(
            "meshcore://send?kind=contact&id=a0000000-0000-0000-0000-000000000001&text=hi+there",
        );
        assert_eq!(
            send_contact,
            Some(ParsedMeshCoreUrl::SendMessage {
                kind: ParsedSendMessageKind::Contact,
                target_id: "A0000000-0000-0000-0000-000000000001".to_owned(),
                text: "hi+there".to_owned(),
                target_label: None,
            })
        );

        let send_channel = parse_meshcore_url("meshcore://send?kind=channel&name=Public&text=ping");
        assert_eq!(
            send_channel,
            Some(ParsedMeshCoreUrl::SendMessage {
                kind: ParsedSendMessageKind::Channel,
                target_id: "Public".to_owned(),
                text: "ping".to_owned(),
                target_label: Some("Public".to_owned()),
            })
        );

        assert_eq!(
            parse_meshcore_url("meshcore://advert"),
            Some(ParsedMeshCoreUrl::SendAdvert { flood: false })
        );
        assert_eq!(
            parse_meshcore_url("meshcore://advert?reach=flood"),
            Some(ParsedMeshCoreUrl::SendAdvert { flood: true })
        );

        assert_eq!(parse_meshcore_url("meshcore://unknown?foo=bar"), None);
        assert_eq!(parse_meshcore_url("https://example.com"), None);
    }
}
