use crate::grapheme::graphemes;
use crate::meshseq::clean_mesh_seq_name;

pub const MAX_CHANNEL_SENDER_DISPLAY_NAME_GRAPHEMES: usize = 128;

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ChannelSenderDisplayName {
    pub display: String,
    pub match_key: String,
}

impl ChannelSenderDisplayName {
    pub fn normalize(raw: &str) -> Option<Self> {
        let trimmed = raw.trim();
        if trimmed.is_empty()
            || graphemes(trimmed).count() > MAX_CHANNEL_SENDER_DISPLAY_NAME_GRAPHEMES
        {
            return None;
        }
        Some(Self {
            match_key: trimmed.to_lowercase(),
            display: trimmed.to_owned(),
        })
    }

    pub fn normalize_for_wire(raw: &str, is_mesh_seq_datagram: bool) -> Option<Self> {
        if is_mesh_seq_datagram {
            let cleaned = clean_mesh_seq_name(raw);
            Self::normalize(&cleaned)
        } else {
            Self::normalize(raw)
        }
    }

    pub fn matches(&self, other: &Self) -> bool {
        self.match_key == other.match_key
    }
}

pub fn normalize_channel_sender_display_name(
    raw: &str,
    is_mesh_seq_datagram: bool,
) -> Option<ChannelSenderDisplayName> {
    ChannelSenderDisplayName::normalize_for_wire(raw, is_mesh_seq_datagram)
}

pub fn channel_sender_display_names_match(lhs: &str, rhs: &str) -> bool {
    match (
        ChannelSenderDisplayName::normalize(lhs),
        ChannelSenderDisplayName::normalize(rhs),
    ) {
        (Some(a), Some(b)) => a.matches(&b),
        _ => false,
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ChannelMessageParts {
    pub sender_name: String,
    pub message_text: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ChannelMessageOriginalFields {
    pub sender: Option<String>,
    pub body: String,
}

fn trim_horizontal_whitespace(s: &str) -> &str {
    s.trim_matches([' ', '\t'])
}

/// Parses `"NodeName: MessageText"` format from decrypted channel messages.
///
/// Trims only horizontal whitespace (`' '` and `'\t'`) around the sender and body so multiline
/// messages starting or ending with `\n` preserve their newlines identically across Apple and Android.
pub fn parse_channel_message(text: &str) -> Option<ChannelMessageParts> {
    let colon_index = text.find(':')?;
    if colon_index == 0 {
        return None;
    }
    let sender_name = trim_horizontal_whitespace(&text[..colon_index]).to_owned();
    let after_colon = &text[colon_index + 1..];
    let message_text = if after_colon.is_empty() {
        String::new()
    } else {
        trim_horizontal_whitespace(after_colon).to_owned()
    };
    Some(ChannelMessageParts {
        sender_name,
        message_text,
    })
}

/// Removes the sender delimiter and its single framing ASCII space for rule matching,
/// preserving newlines, tabs, and any additional leading/trailing whitespace.
pub fn extract_channel_message_original_fields(text: &str) -> ChannelMessageOriginalFields {
    let Some(colon_index) = text.find(':') else {
        return ChannelMessageOriginalFields {
            sender: None,
            body: text.to_owned(),
        };
    };
    if colon_index == 0 {
        return ChannelMessageOriginalFields {
            sender: None,
            body: text.to_owned(),
        };
    }
    let sender = Some(text[..colon_index].to_owned());
    let rest = &text[colon_index + 1..];
    let body = rest.strip_prefix(' ').unwrap_or(rest).to_owned();
    ChannelMessageOriginalFields { sender, body }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalizes_whitespace_and_unicode_case_independently_of_locale() {
        let norm = normalize_channel_sender_display_name("  Älice \n\t ", false).unwrap();
        assert_eq!(norm.display, "Älice");
        assert_eq!(norm.match_key, "älice");

        assert!(channel_sender_display_names_match("  Alice ", "ALICE"));
        assert!(channel_sender_display_names_match("Älice", "äLICE"));
        assert!(!channel_sender_display_names_match("Alice", "Bob"));
        assert!(!channel_sender_display_names_match("   ", "   "));
        assert!(!channel_sender_display_names_match("", ""));
        assert_eq!(normalize_channel_sender_display_name("", false), None);
        assert_eq!(
            normalize_channel_sender_display_name(" \t\r\n\u{00A0} ", false),
            None
        );
    }

    #[test]
    fn enforces_grapheme_length_limit() {
        let family_emoji = "\u{1F468}\u{200D}\u{1F469}\u{200D}\u{1F467}\u{200D}\u{1F466}";
        let at_limit = family_emoji.repeat(MAX_CHANNEL_SENDER_DISPLAY_NAME_GRAPHEMES);
        assert!(normalize_channel_sender_display_name(&at_limit, false).is_some());

        let over_limit = family_emoji.repeat(MAX_CHANNEL_SENDER_DISPLAY_NAME_GRAPHEMES + 1);
        assert_eq!(
            normalize_channel_sender_display_name(&over_limit, false),
            None
        );
        assert!(!channel_sender_display_names_match(
            &over_limit,
            &over_limit
        ));
    }

    #[test]
    fn mesh_seq_datagram_mode_cleans_bidi_and_control_characters() {
        let cleaned = normalize_channel_sender_display_name("\u{202E}Ada\u{00A0}", true).unwrap();
        assert_eq!(cleaned.display, "Ada");
        assert_eq!(cleaned.match_key, "ada");

        assert_eq!(
            normalize_channel_sender_display_name("\u{FEFF}\u{202E}\u{00A0}", true),
            None
        );
    }
}
