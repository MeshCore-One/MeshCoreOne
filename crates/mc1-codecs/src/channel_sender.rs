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
