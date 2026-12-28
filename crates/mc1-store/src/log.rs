pub use mc1_codecs::log_redaction::LogRedaction;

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
