use std::mem;

pub const NAME_MAX_CODE_POINTS: usize = 32;
pub const MESSAGE_MAX_CODE_POINTS: usize = 40;

fn clean_mesh_seq_scalars(text: &str, max_code_points: usize) -> String {
    let (mut chars, mut space) = (Vec::with_capacity(text.len()), false);
    for ch in text.chars() {
        let cp = ch as u32;
        if is_msg_space(cp) {
            space |= !chars.is_empty();
        } else if !is_msg_dropped(cp) {
            if mem::take(&mut space) {
                chars.push(' ');
            }
            chars.push(ch);
        }
    }
    trim_edges(&mut chars);
    chars.truncate(max_code_points);
    trim_edges(&mut chars);
    chars.into_iter().collect()
}

pub fn clean_mesh_seq_name(name: &str) -> String {
    clean_mesh_seq_scalars(name, NAME_MAX_CODE_POINTS)
}

pub fn clean_mesh_seq_message(bytes: &[u8]) -> Option<String> {
    let cleaned = clean_mesh_seq_scalars(&String::from_utf8_lossy(bytes), MESSAGE_MAX_CODE_POINTS);
    (!cleaned.is_empty()).then_some(cleaned)
}

pub fn clean_mesh_seq_text(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    for ch in text.chars() {
        let cp = ch as u32;
        if matches!(cp, 0x201C..=0x201F | 0x2033 | 0x02BA) {
            out.push('"');
        } else if cp == 0x2026 {
            out.push_str("...");
        } else if !is_dropped_text_scalar(cp) {
            out.push(ch);
        }
    }
    out
}

pub fn trim_mesh_seq_text_edges(text: &str) -> String {
    text.trim_matches(|c: char| is_dropped_text_scalar(c as u32))
        .to_owned()
}

pub(crate) const fn is_token_whitespace_scalar(cp: u32) -> bool {
    is_msg_space(cp) || is_msg_trim(cp) || cp == 0x0085
}

pub(crate) const fn is_invisible_dropped_scalar(cp: u32) -> bool {
    matches!(cp, 0x001C..=0x001F | 0x200B..=0x200D | 0x2060 | 0xFEFF)
}

pub(crate) const fn is_dropped_text_scalar(cp: u32) -> bool {
    is_token_whitespace_scalar(cp) || is_invisible_dropped_scalar(cp)
}

const fn is_msg_space(cp: u32) -> bool {
    matches!(cp, 0x0009..=0x000D | 0x0020 | 0x2028 | 0x2029)
}

const fn is_msg_trim(cp: u32) -> bool {
    matches!(
        cp,
        0x0020 | 0x00A0 | 0x1680 | 0x2000..=0x200A | 0x202F | 0x205F | 0x3000
    )
}

const fn is_msg_dropped(cp: u32) -> bool {
    matches!(
        cp,
        0x0000..=0x001F
            | 0x007F..=0x009F
            | 0x061C
            | 0x200E
            | 0x200F
            | 0x202A..=0x202E
            | 0x2066..=0x2069
            | 0xFEFF
    )
}

fn trim_edges(chars: &mut Vec<char>) {
    match chars.iter().position(|&c| !is_msg_trim(c as u32)) {
        Some(s) => drop(chars.drain(..s)),
        None => chars.clear(),
    }
    while chars.last().is_some_and(|&c| is_msg_trim(c as u32)) {
        chars.pop();
    }
}
