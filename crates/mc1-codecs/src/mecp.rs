use std::ops::Range;

pub const MECP_WIRE_PREFIX: &str = "MECP/";
pub const MECP_MAX_UTF8_BYTES: usize = 200;
pub const MECP_ETA_CODE: &str = "R03";

const MAX_HOUR: u8 = 23;
const MINUTES_PER_HOUR: i64 = 60;
const MINUTES_PER_DAY: i64 = 1440;
const MAX_APP_DESIGNATOR_BYTES: usize = 32;
const MAX_LATITUDE: f64 = 90.0;
const MAX_LONGITUDE: f64 = 180.0;
const MAX_CALLSIGN_BYTES: usize = 12;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum MecpSeverity {
    Mayday = 0,
    Urgent = 1,
    Safety = 2,
    Routine = 3,
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct MecpMessage {
    pub severity: MecpSeverity,
    pub codes: Vec<String>,
    pub freetext: Option<String>,
    pub person_count: Option<i64>,
    pub timestamp_hhmm: Option<String>,
    pub eta_minutes: Option<i64>,
    pub display_tail: Option<String>,
}

pub fn matches_envelope(input: &str) -> bool {
    parse_envelope(input).is_some()
}

pub fn decode(input: &str) -> Option<MecpMessage> {
    let envelope = parse_envelope(input)?;
    let codes: Vec<String> = envelope.codes.split(' ').map(str::to_string).collect();
    let freetext = envelope.freetext.map(str::to_string);
    let extraction = extract(envelope.freetext, &codes);
    Some(MecpMessage {
        severity: envelope.severity,
        codes,
        freetext,
        person_count: extraction.person_count,
        timestamp_hhmm: extraction.timestamp_hhmm,
        eta_minutes: extraction.eta_minutes,
        display_tail: extraction.display_tail,
    })
}

pub const fn severity_label(severity: MecpSeverity) -> &'static str {
    match severity {
        MecpSeverity::Mayday => "MAYDAY",
        MecpSeverity::Urgent => "URGENT",
        MecpSeverity::Safety => "SAFETY",
        MecpSeverity::Routine => "ROUTINE",
    }
}

pub fn code_description(code: &str) -> Option<&'static str> {
    match code {
        "M01" => Some("Injury"),
        "M02" => Some("Unconscious person"),
        "M03" => Some("Breathing difficulty"),
        "M04" => Some("Cardiac event"),
        "M05" => Some("Hypothermia"),
        "M06" => Some("Severe bleeding"),
        "M07" => Some("Fracture / immobile"),
        "M08" => Some("Burns"),
        "M09" => Some("Multiple casualties"),
        "M10" => Some("Deceased"),
        "M11" => Some("Animal bite / sting"),
        "M12" => Some("Allergic reaction / anaphylaxis"),
        "M13" => Some("Poisoning / toxic exposure"),
        "M14" => Some("Persons located alive"),
        "M15" => Some("Area searched, no victims found"),
        "M16" => Some("Medical supply drop needed"),
        "M17" => Some("Heat stroke"),
        "M18" => Some("Stroke"),
        "M19" => Some("Head trauma"),
        "M20" => Some("Medical evacuation needed"),
        "T01" => Some("Road blocked"),
        "T02" => Some("Bridge out"),
        "T03" => Some("Building collapsed"),
        "T04" => Some("Flooding"),
        "T05" => Some("Landslide"),
        "T06" => Some("Power out"),
        "T07" => Some("Fire"),
        "T08" => Some("Avalanche"),
        "T09" => Some("Path impassable"),
        "T10" => Some("Shelter available"),
        "T11" => Some("Drowning / water rescue needed"),
        "T12" => Some("Water contamination"),
        "T13" => Some("Earthquake"),
        "T14" => Some("Gas leak"),
        "T15" => Some("Chemical spill / HAZMAT"),
        "T16" => Some("Vehicle accident"),
        "T17" => Some("Vehicle fire"),
        "T18" => Some("Railroad track damage / derailment"),
        "T19" => Some("Dam damaged / collapsed"),
        "T20" => Some("Power line / tower down"),
        "W01" => Some("Storm approaching"),
        "W02" => Some("Visibility zero"),
        "W03" => Some("Extreme cold"),
        "W04" => Some("Extreme heat"),
        "W05" => Some("Air quality danger"),
        "W06" => Some("Tsunami / tidal surge warning"),
        "W07" => Some("Tornado"),
        "W08" => Some("Tropical cyclone / hurricane"),
        "S01" => Some("Need water"),
        "S02" => Some("Need food"),
        "S03" => Some("Need medication"),
        "S04" => Some("Need battery / power"),
        "S05" => Some("Need fuel"),
        "S06" => Some("Need tools / equipment"),
        "S07" => Some("Need shelter / space"),
        "P01" => Some("Stranded / stuck"),
        "P02" => Some("Evacuating toward"),
        "P03" => Some("Sheltering in place"),
        "P04" => Some("En route to"),
        "P05" => Some("At GPS coordinates"),
        "P06" => Some("Lost"),
        "P07" => Some("Group separated"),
        "C01" => Some("Send rescue"),
        "C02" => Some("Need transport"),
        "C03" => Some("Relay this message"),
        "C04" => Some("Confirm received"),
        "C05" => Some("How many people"),
        "C06" => Some("What is status"),
        "C07" => Some("Can you reach"),
        "C08" => Some("Rendezvous at"),
        "R01" => Some("Acknowledged"),
        "R02" => Some("Help coming"),
        "R03" => Some("ETA"),
        "R04" => Some("Cannot assist"),
        "R05" => Some("Redirecting to"),
        "R06" => Some("Stand by"),
        "R07" => Some("Situation resolved / all clear"),
        "D01" => Some("This is a drill"),
        "D02" => Some("This is a test"),
        "D03" => Some("End of drill"),
        "D04" => Some("Ignore previous — sent in error"),
        "D05" => Some("End of test"),
        "L01" => Some("Beer / drinks"),
        "L02" => Some("Coffee"),
        "L03" => Some("Food ready"),
        "L04" => Some("Summit reached"),
        "L05" => Some("At camp"),
        "L06" => Some("Running late"),
        "L07" => Some("Good signal here"),
        "L08" => Some("Photo opportunity"),
        "L09" => Some("Wildlife spotted"),
        "L10" => Some("Beautiful view"),
        "L11" => Some("Trail conditions good"),
        "L12" => Some("Trail conditions bad"),
        "L13" => Some("Need a break"),
        "L14" => Some("Heading home"),
        "L15" => Some("Good morning / check-in"),
        "L16" => Some("Good night"),
        "L17" => Some("Thank you"),
        "L18" => Some("Having fun"),
        "L19" => Some("Festival / event here"),
        "L20" => Some("Node test / ping"),
        "X01" => Some("Dangerous person / threat nearby"),
        "X02" => Some("Area unsafe — avoid"),
        "X03" => Some("Gunfire / explosions heard"),
        "X04" => Some("Civil unrest / crowd danger"),
        "X05" => Some("Theft / looting reported"),
        "X06" => Some("Authorities / emergency services present"),
        "X07" => Some("Checkpoint / road closure (authority)"),
        "H01" => Some("Have water available"),
        "H02" => Some("Have food available"),
        "H03" => Some("Have medical supplies"),
        "H04" => Some("Have power / charging"),
        "H05" => Some("Have fuel"),
        "H06" => Some("Have tools / equipment"),
        "H07" => Some("Have shelter / space"),
        "H08" => Some("Have transport / vehicle"),
        "B01" => Some("Automated distress beacon active — sender may be unresponsive"),
        "B02" => Some("Beacon acknowledged — reduce transmission rate"),
        "B03" => Some("Cancel beacon — I am OK"),
        _ => None,
    }
}

pub fn searchable_text(input: &str) -> Option<String> {
    let msg = decode(input)?;
    let mut parts: Vec<&str> = Vec::with_capacity(2 + msg.codes.len());
    parts.push(input.trim_end_matches(['\r', '\n']));
    parts.push(severity_label(msg.severity));
    for code in &msg.codes {
        if let Some(desc) = code_description(code) {
            parts.push(desc);
        }
    }
    Some(parts.join(" "))
}

struct Envelope<'a> {
    severity: MecpSeverity,
    codes: &'a str,
    freetext: Option<&'a str>,
}

#[derive(Default)]
struct Extraction {
    person_count: Option<i64>,
    timestamp_hhmm: Option<String>,
    eta_minutes: Option<i64>,
    display_tail: Option<String>,
}

fn parse_envelope(input: &str) -> Option<Envelope<'_>> {
    if !input.starts_with(MECP_WIRE_PREFIX) {
        return None;
    }
    let stripped = strip_trailing_line_ending(input);
    let last = stripped.chars().next_back()?;
    if last == ' ' || last == '\t' || stripped.chars().any(is_line_break) {
        return None;
    }

    let after_prefix = stripped.get(MECP_WIRE_PREFIX.len()..)?;
    let bytes = after_prefix.as_bytes();
    if bytes.len() < 5 || bytes[1] != b'/' {
        return None;
    }
    let severity = match bytes[0] {
        b'0' => MecpSeverity::Mayday,
        b'1' => MecpSeverity::Urgent,
        b'2' => MecpSeverity::Safety,
        b'3' => MecpSeverity::Routine,
        _ => return None,
    };

    let body = after_prefix.get(2..)?;
    let body_bytes = body.as_bytes();
    if !is_code_at(body_bytes, 0) {
        return None;
    }

    let mut codes_end = 3;
    let mut code_count = 1usize;
    while body_bytes.get(codes_end) == Some(&b' ') && is_code_at(body_bytes, codes_end + 1) {
        codes_end += 4;
        code_count += 1;
    }

    let tail = body.get(codes_end..)?;
    if tail.is_empty() {
        return Some(Envelope {
            severity,
            codes: body.get(..codes_end)?,
            freetext: None,
        });
    }

    if let Some(ft) = tail.strip_prefix(' ')
        && !ft.is_empty()
        && !ft.starts_with([' ', '\t'])
    {
        return Some(Envelope {
            severity,
            codes: body.get(..codes_end)?,
            freetext: Some(ft),
        });
    }

    // Backtrack one greedy code so a trailing code followed by non-space or extra spaces starts freetext.
    if code_count > 1 {
        let prev_codes_end = codes_end - 4;
        return Some(Envelope {
            severity,
            codes: body.get(..prev_codes_end)?,
            freetext: body.get(prev_codes_end + 1..),
        });
    }

    None
}

fn strip_trailing_line_ending(input: &str) -> &str {
    let without_lf = input.strip_suffix('\n').unwrap_or(input);
    without_lf.strip_suffix('\r').unwrap_or(without_lf)
}

fn is_line_break(ch: char) -> bool {
    matches!(
        ch,
        '\u{000A}' | '\u{000C}' | '\u{000D}' | '\u{0085}' | '\u{2028}' | '\u{2029}'
    )
}

fn is_code_at(bytes: &[u8], start: usize) -> bool {
    let Some(slice) = bytes.get(start..start + 3) else {
        return false;
    };
    slice[0].is_ascii_uppercase() && slice[1].is_ascii_digit() && slice[2].is_ascii_digit()
}

fn is_private_use_code(code: &str) -> bool {
    let bytes = code.as_bytes();
    bytes.len() == 3 && bytes[0] == b'U' && bytes[1].is_ascii_digit() && bytes[2].is_ascii_digit()
}

fn extract(freetext: Option<&str>, codes: &[String]) -> Extraction {
    let Some(text) = freetext else {
        return Extraction::default();
    };
    let mut claimed: Vec<Range<usize>> = Vec::new();
    let mut removed: Vec<Range<usize>> = Vec::new();
    let mut out = Extraction::default();

    // Claim order is fixed by MECP §6.1: app designator, GPS, timestamp, callsign, person count, then R03 duration.
    if let Some(designator) = app_designator(text, codes) {
        claimed.push(designator);
    }

    if let Some(position) = first_position(text, &claimed) {
        claimed.push(position);
    }

    if let Some((hhmm, range)) = first_timestamp(text, &claimed) {
        out.timestamp_hhmm = Some(hhmm);
        claimed.push(range.clone());
        removed.push(range);
    }

    if let Some(callsign) = first_callsign(text, &claimed) {
        claimed.push(callsign);
    }

    if let Some((count, range)) = first_pax(text, &claimed) {
        out.person_count = Some(count);
        claimed.push(range.clone());
        removed.push(range);
    }

    if codes.iter().any(|c| c == MECP_ETA_CODE)
        && let Some((minutes, range)) = duration(text, &claimed)
    {
        out.eta_minutes = Some(minutes);
        claimed.push(range.clone());
        removed.push(range);
    }

    out.display_tail = removing(&mut removed, text);
    out
}

fn overlaps(claimed: &[Range<usize>], range: &Range<usize>) -> bool {
    claimed
        .iter()
        .any(|existing| existing.start < range.end && range.start < existing.end)
}

fn is_boundary(ch: char) -> bool {
    matches!(
        ch as u32,
        0x0009
            | 0x000A
            | 0x000C
            | 0x000D
            | 0x0020
            | 0x0021
            | 0x0022
            | 0x0027
            | 0x0028
            | 0x0029
            | 0x002C
            | 0x002E
            | 0x003A
            | 0x003B
            | 0x003F
            | 0x005B
            | 0x005D
            | 0x007B
            | 0x007D
            | 0x00A0
            | 0x1680
            | 0x2000..=0x200A
            | 0x202F
            | 0x205F
            | 0x3000
            | 0x060C
            | 0x061B
            | 0x061F
            | 0x06D4
            | 0x00AB
            | 0x00BB
            | 0x2013
            | 0x2014
            | 0x2018..=0x201D
            | 0x2026
            | 0x3001
            | 0x3002
            | 0x300C..=0x300F
            | 0x3010
            | 0x3011
            | 0xFF01
            | 0xFF08
            | 0xFF09
            | 0xFF0C
            | 0xFF0E
            | 0xFF1A
            | 0xFF1B
            | 0xFF1F
    )
}

fn is_bounded(range: &Range<usize>, text: &str) -> bool {
    let before = range.start == 0
        || text
            .get(..range.start)
            .and_then(|prefix| prefix.chars().next_back())
            .is_some_and(is_boundary);
    let after = range.end == text.len()
        || text
            .get(range.end..)
            .and_then(|suffix| suffix.chars().next())
            .is_some_and(is_boundary);
    before && after
}

fn app_designator(text: &str, codes: &[String]) -> Option<Range<usize>> {
    if !codes.iter().any(|c| is_private_use_code(c)) {
        return None;
    }
    let bytes = text.as_bytes();
    if !bytes.first().is_some_and(u8::is_ascii_lowercase) {
        return None;
    }
    let mut end = 1;
    let max_end = bytes.len().min(MAX_APP_DESIGNATOR_BYTES);
    while end < max_end {
        let b = bytes[end];
        if b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-' {
            end += 1;
        } else {
            break;
        }
    }
    let range = 0..end;
    is_bounded(&range, text).then_some(range)
}

struct PositionMatch {
    range: Range<usize>,
    lat: Range<usize>,
    lon: Range<usize>,
}

fn first_position(text: &str, claimed: &[Range<usize>]) -> Option<Range<usize>> {
    let bytes = text.as_bytes();
    let mut cursor = 0;
    while cursor < bytes.len() {
        let m = find_first_position_match(bytes, cursor)?;
        let valid = is_bounded(&m.range, text)
            && !overlaps(claimed, &m.range)
            && text
                .get(m.lat)
                .and_then(|s| s.parse::<f64>().ok())
                .is_some_and(|lat| lat.abs() <= MAX_LATITUDE)
            && text
                .get(m.lon)
                .and_then(|s| s.parse::<f64>().ok())
                .is_some_and(|lon| lon.abs() <= MAX_LONGITUDE);
        if valid {
            return Some(m.range);
        }
        cursor = m.range.end;
    }
    None
}

fn scan_ascii_digits(bytes: &[u8], start: usize) -> Option<usize> {
    if !bytes.get(start).is_some_and(u8::is_ascii_digit) {
        return None;
    }
    let mut end = start + 1;
    while end < bytes.len() && bytes[end].is_ascii_digit() {
        end += 1;
    }
    Some(end)
}

fn skip_optional_space(bytes: &[u8], pos: usize) -> usize {
    if bytes.get(pos) == Some(&b' ') {
        pos + 1
    } else {
        pos
    }
}

fn find_first_position_match(bytes: &[u8], cursor: usize) -> Option<PositionMatch> {
    let mut pos = cursor;
    while pos < bytes.len() {
        let d1_start = match bytes[pos] {
            b'+' | b'-' => pos + 1,
            _ => pos,
        };
        let Some(d1_end) = scan_ascii_digits(bytes, d1_start) else {
            pos += 1;
            continue;
        };

        if let Some(m) = match_position_tail(bytes, pos, d1_end) {
            return Some(m);
        }

        pos = d1_end;
    }
    None
}

fn match_position_tail(bytes: &[u8], start: usize, d1_end: usize) -> Option<PositionMatch> {
    if bytes.get(d1_end) != Some(&b'.') {
        return None;
    }
    let f1_end = scan_ascii_digits(bytes, d1_end + 1)?;
    if bytes.get(f1_end) != Some(&b',') {
        return None;
    }
    let lon_start = skip_optional_space(bytes, f1_end + 1);
    let d2_start = if matches!(bytes.get(lon_start), Some(b'+' | b'-')) {
        lon_start + 1
    } else {
        lon_start
    };
    let d2_end = scan_ascii_digits(bytes, d2_start)?;
    if bytes.get(d2_end) != Some(&b'.') {
        return None;
    }
    let f2_end = scan_ascii_digits(bytes, d2_end + 1)?;

    Some(PositionMatch {
        range: start..f2_end,
        lat: start..f1_end,
        lon: lon_start..f2_end,
    })
}

fn first_callsign(text: &str, claimed: &[Range<usize>]) -> Option<Range<usize>> {
    let bytes = text.as_bytes();
    let mut cursor = 0;
    while cursor < bytes.len() {
        let rel = bytes.get(cursor..)?.iter().position(|&b| b == b'~')?;
        let tilde = cursor + rel;
        let body_start = tilde + 1;
        if !bytes.get(body_start).is_some_and(u8::is_ascii_alphanumeric) {
            cursor = body_start;
            continue;
        }
        let mut end = body_start + 1;
        while end < bytes.len() && bytes[end].is_ascii_alphanumeric() {
            end += 1;
        }
        while bytes.get(end) == Some(&b'/')
            && bytes.get(end + 1).is_some_and(u8::is_ascii_alphanumeric)
        {
            end += 2;
            while end < bytes.len() && bytes[end].is_ascii_alphanumeric() {
                end += 1;
            }
        }
        let range = tilde..end;
        if is_bounded(&range, text)
            && !overlaps(claimed, &range)
            && end - body_start <= MAX_CALLSIGN_BYTES
        {
            return Some(range);
        }
        cursor = end;
    }
    None
}

fn first_timestamp(text: &str, claimed: &[Range<usize>]) -> Option<(String, Range<usize>)> {
    let bytes = text.as_bytes();
    let mut cursor = 0;
    while cursor < bytes.len() {
        let rel = bytes.get(cursor..)?.iter().position(|&b| b == b'@')?;
        let at = cursor + rel;
        if let Some((hour, minute, end)) = match_timestamp_at(text, at) {
            let range = at..end;
            if is_bounded(&range, text) && !overlaps(claimed, &range) {
                let mut hhmm = String::with_capacity(4);
                if hour.len() == 1 {
                    hhmm.push('0');
                }
                hhmm.push_str(hour);
                hhmm.push_str(minute);
                return Some((hhmm, range));
            }
            cursor = end;
        } else {
            cursor = at + 1;
        }
    }
    None
}

fn match_timestamp_at(text: &str, at: usize) -> Option<(&str, &str, usize)> {
    let bytes = text.as_bytes();
    let h_start = at + 1;
    let s = bytes.get(h_start..)?;

    if s.len() >= 2
        && s[0] == b'2'
        && (b'0'..=b'3').contains(&s[1])
        && let Some((minute, end)) = match_optional_colon_minutes(text, h_start + 2)
    {
        return Some((text.get(h_start..h_start + 2)?, minute, end));
    }

    if s.len() >= 2
        && (s[0] == b'0' || s[0] == b'1')
        && s[1].is_ascii_digit()
        && let Some((minute, end)) = match_optional_colon_minutes(text, h_start + 2)
    {
        return Some((text.get(h_start..h_start + 2)?, minute, end));
    }

    if !s.is_empty()
        && s[0].is_ascii_digit()
        && let Some((minute, end)) = match_optional_colon_minutes(text, h_start + 1)
    {
        return Some((text.get(h_start..h_start + 1)?, minute, end));
    }

    None
}

fn match_optional_colon_minutes(text: &str, pos: usize) -> Option<(&str, usize)> {
    let bytes = text.as_bytes();
    let m_start = if bytes.get(pos) == Some(&b':') {
        pos + 1
    } else {
        pos
    };
    let slice = bytes.get(m_start..m_start + 2)?;
    if (b'0'..=b'5').contains(&slice[0]) && slice[1].is_ascii_digit() {
        let end = m_start + 2;
        Some((text.get(m_start..end)?, end))
    } else {
        None
    }
}

fn first_pax(text: &str, claimed: &[Range<usize>]) -> Option<(i64, Range<usize>)> {
    let bytes = text.as_bytes();
    let mut i = 0;
    while i < bytes.len() {
        let Some(digit_end) = scan_ascii_digits(bytes, i) else {
            i += 1;
            continue;
        };
        let start = i;
        i = digit_end;
        let nonzero = bytes
            .get(start..digit_end)?
            .iter()
            .position(|&b| b != b'0')
            .map(|offset| start + offset);
        let Some(nonzero) = nonzero else {
            continue;
        };

        let pax_start = skip_optional_space(bytes, digit_end);
        let Some(unit) = bytes.get(pax_start..pax_start + 3) else {
            continue;
        };
        if !unit.eq_ignore_ascii_case(b"pax") {
            continue;
        }

        let end = pax_start + 3;
        let range = start..end;
        let digits = text.get(start..digit_end)?;
        if is_bounded(&range, text)
            && !overlaps(claimed, &range)
            && is_valid_number(digits, start, text, claimed)
        {
            let count = text.get(nonzero..digit_end)?.parse::<i64>().ok()?;
            return Some((count, range));
        }
        i = end;
    }
    None
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum DurationUnit {
    HoursMinutes,
    Hours,
    Minutes,
    Days,
}

impl DurationUnit {
    const ALL: [Self; 4] = [Self::HoursMinutes, Self::Hours, Self::Minutes, Self::Days];

    fn minutes_per_unit(self) -> i64 {
        match self {
            Self::HoursMinutes | Self::Hours => MINUTES_PER_HOUR,
            Self::Minutes => 1,
            Self::Days => MINUTES_PER_DAY,
        }
    }
}

struct DurationMatch {
    range: Range<usize>,
    count_range: Range<usize>,
    extra_range: Option<Range<usize>>,
}

fn duration(text: &str, claimed: &[Range<usize>]) -> Option<(i64, Range<usize>)> {
    let mut best: Option<(i64, Range<usize>)> = None;
    for unit in DurationUnit::ALL {
        let Some(candidate) = first_duration(unit, text, claimed) else {
            continue;
        };
        if let Some((_, ref best_range)) = best
            && best_range.start <= candidate.1.start
        {
            continue;
        }
        best = Some(candidate);
    }
    best.or_else(|| bare_duration(text, claimed))
}

fn first_duration(
    unit: DurationUnit,
    text: &str,
    claimed: &[Range<usize>],
) -> Option<(i64, Range<usize>)> {
    let mut cursor = 0;
    while cursor < text.len() {
        let m = find_first_duration_match(unit, text, cursor)?;
        if !is_bounded(&m.range, text) {
            cursor = if m.range.start < m.count_range.start {
                m.range.start + 1
            } else {
                // Interior digits of the same run are preceded by a digit and cannot be bounded.
                m.count_range.end
            };
            continue;
        }
        let count = text.get(m.count_range.clone())?;
        let extra = match m.extra_range {
            Some(ref r) => Some(text.get(r.clone())?),
            None => None,
        };
        if !overlaps(claimed, &m.range)
            && is_valid_number(count, m.count_range.start, text, claimed)
            && let Some(minutes) = parse_duration_minutes(count, extra, unit)
            && minutes > 0
        {
            return Some((minutes, m.range));
        }
        cursor = m.range.end;
    }
    None
}

fn find_first_duration_match(
    unit: DurationUnit,
    text: &str,
    cursor: usize,
) -> Option<DurationMatch> {
    let bytes = text.as_bytes();
    let mut pos = cursor;
    while pos < bytes.len() {
        let b = bytes[pos];
        if b == b'E' || b == b'e' {
            if bytes
                .get(pos..pos + 3)
                .is_some_and(|s| s.eq_ignore_ascii_case(b"eta"))
            {
                let num_start = skip_optional_space(bytes, pos + 3);
                if let Some(m) = match_duration_from_number(unit, bytes, pos, num_start) {
                    return Some(m);
                }
            }
            pos += 1;
            continue;
        }
        if let Some(digit_end) = scan_ascii_digits(bytes, pos) {
            if let Some(m) = match_duration_from_number(unit, bytes, pos, pos) {
                return Some(m);
            }
            pos = digit_end;
            continue;
        }
        pos += 1;
    }
    None
}

fn match_duration_from_number(
    unit: DurationUnit,
    bytes: &[u8],
    match_start: usize,
    num_start: usize,
) -> Option<DurationMatch> {
    let num_end = scan_ascii_digits(bytes, num_start)?;
    let after_num = skip_optional_space(bytes, num_end);

    match unit {
        DurationUnit::Hours => {
            matches!(bytes.get(after_num), Some(b'H' | b'h')).then_some(DurationMatch {
                range: match_start..after_num + 1,
                count_range: num_start..num_end,
                extra_range: None,
            })
        }
        DurationUnit::Minutes => bytes
            .get(after_num..after_num + 3)
            .is_some_and(|s| s.eq_ignore_ascii_case(b"min"))
            .then_some(DurationMatch {
                range: match_start..after_num + 3,
                count_range: num_start..num_end,
                extra_range: None,
            }),
        DurationUnit::Days => {
            matches!(bytes.get(after_num), Some(b'D' | b'd')).then_some(DurationMatch {
                range: match_start..after_num + 1,
                count_range: num_start..num_end,
                extra_range: None,
            })
        }
        DurationUnit::HoursMinutes => {
            if !matches!(bytes.get(after_num), Some(b'H' | b'h')) {
                return None;
            }
            let after_h = skip_optional_space(bytes, after_num + 1);
            let extra_end = scan_ascii_digits(bytes, after_h)?;
            let after_extra = skip_optional_space(bytes, extra_end);
            bytes
                .get(after_extra..after_extra + 3)
                .is_some_and(|s| s.eq_ignore_ascii_case(b"min"))
                .then_some(DurationMatch {
                    range: match_start..after_extra + 3,
                    count_range: num_start..num_end,
                    extra_range: Some(after_h..extra_end),
                })
        }
    }
}

fn bare_duration(text: &str, claimed: &[Range<usize>]) -> Option<(i64, Range<usize>)> {
    let bytes = text.as_bytes();
    let num_start = if bytes
        .get(0..3)
        .is_some_and(|s| s.eq_ignore_ascii_case(b"eta"))
    {
        skip_optional_space(bytes, 3)
    } else {
        0
    };
    let end = scan_ascii_digits(bytes, num_start)?;

    let range = 0..end;
    let digits = text.get(num_start..end)?;
    if overlaps(claimed, &range)
        || is_followed_by_fraction_or_clock_minutes(end, text, claimed)
        || !is_bounded(&range, text)
        || is_colon_clock_minutes(digits, num_start, text, claimed)
    {
        return None;
    }
    let minutes = digits.parse::<i64>().ok()?;
    (minutes > 0).then_some((minutes, range))
}

fn parse_duration_minutes(count: &str, extra: Option<&str>, unit: DurationUnit) -> Option<i64> {
    let value = count.parse::<i64>().ok()?;
    let scaled = value.checked_mul(unit.minutes_per_unit())?;
    let Some(extra) = extra else {
        return Some(scaled);
    };
    let extra_minutes = extra.parse::<i64>().ok()?;
    scaled.checked_add(extra_minutes)
}

fn byte_at(index: usize, bytes: &[u8], claimed: &[Range<usize>]) -> Option<u8> {
    let &b = bytes.get(index)?;
    if claimed.iter().any(|r| r.contains(&index)) {
        Some(b' ')
    } else {
        Some(b)
    }
}

fn is_valid_number(digits: &str, start: usize, text: &str, claimed: &[Range<usize>]) -> bool {
    !is_decimal_fraction(start, text, claimed)
        && !is_colon_clock_minutes(digits, start, text, claimed)
}

fn is_decimal_fraction(before: usize, text: &str, claimed: &[Range<usize>]) -> bool {
    let bytes = text.as_bytes();
    before >= 2
        && matches!(byte_at(before - 1, bytes, claimed), Some(b'.' | b','))
        && byte_at(before - 2, bytes, claimed).is_some_and(|b| b.is_ascii_digit())
}

fn is_colon_clock_minutes(
    digits: &str,
    before: usize,
    text: &str,
    claimed: &[Range<usize>],
) -> bool {
    let d = digits.as_bytes();
    if d.len() != 2 || !(b'0'..=b'5').contains(&d[0]) || !d[1].is_ascii_digit() {
        return false;
    }
    let bytes = text.as_bytes();
    if before < 2 || byte_at(before - 1, bytes, claimed) != Some(b':') {
        return false;
    }
    let colon = before - 1;
    let is_unclaimed_digit =
        |idx: usize| byte_at(idx, bytes, claimed).is_some_and(|b| b.is_ascii_digit());
    let mut hour_start = colon - 1;
    if !is_unclaimed_digit(hour_start) {
        return false;
    }
    if hour_start > 0 && is_unclaimed_digit(hour_start - 1) {
        hour_start -= 1;
    }
    if hour_start > 0 && is_unclaimed_digit(hour_start - 1) {
        return false;
    }
    let Some(hour_str) = text.get(hour_start..colon) else {
        return false;
    };
    hour_str.parse::<u8>().is_ok_and(|hour| hour <= MAX_HOUR)
}

fn is_followed_by_fraction_or_clock_minutes(
    end: usize,
    text: &str,
    claimed: &[Range<usize>],
) -> bool {
    let bytes = text.as_bytes();
    let Some(sep) = byte_at(end, bytes, claimed) else {
        return false;
    };
    match sep {
        b'.' | b',' => byte_at(end + 1, bytes, claimed).is_some_and(|b| b.is_ascii_digit()),
        b':' => {
            byte_at(end + 1, bytes, claimed).is_some_and(|b| (b'0'..=b'5').contains(&b))
                && byte_at(end + 2, bytes, claimed).is_some_and(|b| b.is_ascii_digit())
        }
        _ => false,
    }
}

fn removing(removed: &mut [Range<usize>], text: &str) -> Option<String> {
    if removed.is_empty() {
        return (!text.chars().all(char::is_whitespace)).then(|| text.to_string());
    }
    removed.sort_unstable_by_key(|r| r.start);
    let mut remaining = String::with_capacity(text.len());
    let mut cursor = 0;
    for range in removed.iter() {
        if let Some(chunk) = text.get(cursor..range.start) {
            remaining.push_str(chunk);
        }
        cursor = range.end;
    }
    if let Some(tail) = text.get(cursor..) {
        remaining.push_str(tail);
    }

    let mut collapsed = String::with_capacity(remaining.len());
    for part in remaining.split(' ').filter(|part| !part.is_empty()) {
        if !collapsed.is_empty() {
            collapsed.push(' ');
        }
        collapsed.push_str(part);
    }
    let trimmed = collapsed.trim();
    (!trimmed.is_empty()).then(|| trimmed.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::Value;
    use std::collections::BTreeSet;

    #[test]
    fn boundary_class_has_exact_66_scalars() {
        let count = (0u32..=0x10FFFF)
            .filter_map(char::from_u32)
            .filter(|&ch| is_boundary(ch))
            .count();
        assert_eq!(count, 66);
    }

    #[test]
    fn empty_bare_prefix_bad_severity_and_lowercase_prefix_are_none() {
        for input in ["", "MECP/", "MECP/5/M01", "mecp/0/M01"] {
            assert_eq!(decode(input), None, "{input:?}");
            assert!(!matches_envelope(input), "{input:?}");
        }
    }

    #[test]
    fn message_needs_slash_after_severity_and_at_least_one_code() {
        for input in [
            "MECP/0",
            "MECP/0XM01",
            "MECP/0/",
            "MECP/01/M01",
            "MECP/1/t05 x",
            "MECP/0/M011",
        ] {
            assert_eq!(decode(input), None, "{input:?}");
            assert!(!matches_envelope(input), "{input:?}");
        }
    }

    #[test]
    fn codes_stop_at_first_non_code_and_later_code_stays_in_tail() {
        let message = decode("MECP/1/M09 12pax T03").unwrap();
        assert_eq!(message.severity, MecpSeverity::Urgent);
        assert_eq!(message.codes, vec!["M09"]);
        assert_eq!(message.person_count, Some(12));
        assert_eq!(message.display_tail.as_deref(), Some("T03"));
    }

    #[test]
    fn drill_and_beacon_codes_are_ordinary_codes() {
        let drill = decode("MECP/0/D01 M01").unwrap();
        assert_eq!(drill.severity, MecpSeverity::Mayday);
        assert_eq!(drill.codes, vec!["D01", "M01"]);
        assert_eq!(drill.freetext, None);

        let beacon = decode("MECP/0/B01 M01").unwrap();
        assert_eq!(beacon.codes, vec!["B01", "M01"]);
        assert_eq!(beacon.freetext, None);
    }

    #[test]
    fn codes_and_freetext_separated_by_exactly_one_space() {
        for input in [
            "MECP/0/M01  M02",
            "MECP/0/M01\tM02",
            "MECP/0/M01\u{00A0}help",
            "MECP/1/R03  15",
            "MECP/1/T05 ",
            "MECP/1/T05 help ",
            "MECP/1/T05 help\t",
        ] {
            assert_eq!(decode(input), None, "{input:?}");
        }
    }

    #[test]
    fn code_shaped_word_not_a_whole_code_starts_freetext() {
        let glued = decode("MECP/1/T05 T05x").unwrap();
        assert_eq!(glued.codes, vec!["T05"]);
        assert_eq!(glued.freetext.as_deref(), Some("T05x"));

        let spaced = decode("MECP/1/T05 T05  x").unwrap();
        assert_eq!(spaced.codes, vec!["T05"]);
        assert_eq!(spaced.freetext.as_deref(), Some("T05  x"));
    }

    #[test]
    fn freetext_is_kept_as_sent() {
        let message = decode("MECP/3/L01 see  you\tthere").unwrap();
        assert_eq!(message.severity, MecpSeverity::Routine);
        assert_eq!(message.freetext.as_deref(), Some("see  you\tthere"));
        assert_eq!(message.display_tail.as_deref(), Some("see  you\tthere"));
    }

    #[test]
    fn one_trailing_line_ending_is_removed_before_matching() {
        for input in ["MECP/2/B03\n", "MECP/2/B03\r", "MECP/2/B03\r\n"] {
            let message = decode(input).unwrap();
            assert_eq!(message.severity, MecpSeverity::Safety);
            assert_eq!(message.codes, vec!["B03"]);
            assert_eq!(message.freetext, None);
        }
        let text = decode("MECP/3/L01 see you\r\n").unwrap();
        assert_eq!(text.freetext.as_deref(), Some("see you"));

        for bad in ["MECP/2/B03\n\n", "MECP/2/B03\n\r", "MECP/2/B03\r\n\r\n"] {
            assert_eq!(decode(bad), None, "{bad:?}");
        }
    }

    #[test]
    fn line_break_inside_message_is_not_mecp() {
        for lb in [
            "\n", "\r", "\r\n", "\u{000C}", "\u{0085}", "\u{2028}", "\u{2029}",
        ] {
            let input = format!("MECP/3/L01 a{lb}b");
            assert_eq!(decode(&input), None, "{lb:?}");
        }
    }

    #[test]
    fn r03_eta_fills_eta_and_clears_tail() {
        let spaced = decode("MECP/1/R03 15").unwrap();
        assert_eq!(spaced.eta_minutes, Some(15));
        assert_eq!(spaced.display_tail, None);

        let kept = decode("MECP/1/R03 15 near").unwrap();
        assert_eq!(kept.eta_minutes, Some(15));
        assert_eq!(kept.display_tail.as_deref(), Some("near"));
    }

    #[test]
    fn r03_duration_with_unit_reads_minutes_and_wins_over_bare_number() {
        let cases = [
            ("45min", 45),
            ("2h", 120),
            ("1h30min", 90),
            ("1h 30min", 90),
            ("2d", 2880),
            ("2 h", 120),
            ("45 2h", 120),
            ("ETA45min", 45),
            ("on way, eta 1h", 60),
            ("0h 30min", 30),
            ("1.5h 30min", 30),
        ];
        for (tail, minutes) in cases {
            let message = decode(&format!("MECP/2/R03 {tail}")).unwrap();
            assert_eq!(message.eta_minutes, Some(minutes), "{tail}");
        }
    }

    #[test]
    fn r03_duration_needs_boundaries_positive_value_and_whole_number() {
        for tail in [
            "0min",
            "0",
            "0h 0min",
            "1.5h",
            "47.3769,12.1048",
            "2hours",
            "beta",
        ] {
            let message = decode(&format!("MECP/2/R03 {tail}")).unwrap();
            assert_eq!(message.eta_minutes, None, "{tail}");
        }

        let retried = decode("MECP/2/R03 xeta 45min").unwrap();
        assert_eq!(retried.eta_minutes, Some(45));
        assert_eq!(retried.display_tail.as_deref(), Some("xeta"));

        let unscoped = decode("MECP/2/C01 45min").unwrap();
        assert_eq!(unscoped.eta_minutes, None);

        let overflow_resumes = decode("MECP/2/R03 99999999999999999999h 45min").unwrap();
        assert_eq!(overflow_resumes.eta_minutes, Some(45));
        assert_eq!(
            overflow_resumes.display_tail.as_deref(),
            Some("99999999999999999999h")
        );
    }

    #[test]
    fn r03_bare_hour_before_colon_clock_is_not_eta() {
        for tail in ["14:30", "14:300"] {
            let message = decode(&format!("MECP/2/R03 {tail}")).unwrap();
            assert_eq!(message.eta_minutes, None, "{tail}");
            assert_eq!(message.person_count, None, "{tail}");
            assert_eq!(message.display_tail.as_deref(), Some(tail), "{tail}");
        }
    }

    #[test]
    fn person_count_boundaries_and_formats() {
        for tail in [
            "x4pax",
            "3paxmore",
            "#4pax",
            "*4pax*",
            "4pax\u{000B}water",
            "0pax",
        ] {
            assert_eq!(
                decode(&format!("MECP/1/S01 {tail}")).unwrap().person_count,
                None,
                "{tail}"
            );
        }

        for tail in [
            "4 pax",
            "4PAX",
            "4Pax.",
            "04pax",
            "(4pax)",
            "4pax\u{00A0}water",
            "4pax\u{2009}water",
            "\u{201C}4pax\u{201D}",
            "need,4pax",
            "need.4pax",
        ] {
            assert_eq!(
                decode(&format!("MECP/1/S01 {tail}")).unwrap().person_count,
                Some(4),
                "{tail}"
            );
        }
    }

    #[test]
    fn person_count_skipping_and_overflow_behavior() {
        let zero_skipped = decode("MECP/1/S01 0pax 2pax").unwrap();
        assert_eq!(zero_skipped.person_count, Some(2));
        assert_eq!(zero_skipped.display_tail.as_deref(), Some("0pax"));

        let before = decode("MECP/1/S01 x4pax 2pax").unwrap();
        assert_eq!(before.person_count, Some(2));
        assert_eq!(before.display_tail.as_deref(), Some("x4pax"));

        let after = decode("MECP/1/S01 4paxy 2pax").unwrap();
        assert_eq!(after.person_count, Some(2));
        assert_eq!(after.display_tail.as_deref(), Some("4paxy"));

        let spaced = decode("MECP/1/S01 4 pax water").unwrap();
        assert_eq!(spaced.person_count, Some(4));
        assert_eq!(spaced.display_tail.as_deref(), Some("water"));

        let overflow_alone = decode("MECP/1/S01 99999999999999999999pax").unwrap();
        assert_eq!(overflow_alone.person_count, None);
        assert_eq!(
            overflow_alone.display_tail.as_deref(),
            Some("99999999999999999999pax")
        );

        let overflow_stops_search = decode("MECP/1/S01 99999999999999999999pax 2pax").unwrap();
        assert_eq!(overflow_stops_search.person_count, None);
        assert_eq!(
            overflow_stops_search.display_tail.as_deref(),
            Some("99999999999999999999pax 2pax")
        );
    }

    #[test]
    fn leading_spaced_person_count_is_not_r03_eta() {
        let alone = decode("MECP/2/R03 4 pax").unwrap();
        assert_eq!(alone.eta_minutes, None);
        assert_eq!(alone.person_count, Some(4));
        assert_eq!(alone.display_tail, None);

        let followed = decode("MECP/2/R03 4 pax water").unwrap();
        assert_eq!(followed.eta_minutes, None);
        assert_eq!(followed.person_count, Some(4));
        assert_eq!(followed.display_tail.as_deref(), Some("water"));

        let padded = decode("MECP/2/R03 04 pax water").unwrap();
        assert_eq!(padded.eta_minutes, None);
        assert_eq!(padded.person_count, Some(4));
        assert_eq!(padded.display_tail.as_deref(), Some("water"));

        let separate = decode("MECP/2/R03 45 4pax").unwrap();
        assert_eq!(separate.eta_minutes, Some(45));
        assert_eq!(separate.person_count, Some(4));
        assert_eq!(separate.display_tail, None);
    }

    #[test]
    fn decimal_fraction_and_colon_clock_minutes_are_not_person_counts() {
        for tail in ["1.5 pax", "2,5 pax"] {
            let message = decode(&format!("MECP/1/S01 {tail}")).unwrap();
            assert_eq!(message.person_count, None, "{tail}");
            assert_eq!(message.display_tail.as_deref(), Some(tail), "{tail}");
        }

        let resumed = decode("MECP/1/S01 1.5 pax 2 pax").unwrap();
        assert_eq!(resumed.person_count, Some(2));
        assert_eq!(resumed.display_tail.as_deref(), Some("1.5 pax"));

        for tail in ["@6:30pax", "14:30pax", "@6:05pax"] {
            let message = decode(&format!("MECP/1/S01 {tail}")).unwrap();
            assert_eq!(message.person_count, None, "{tail}");
            assert_eq!(message.display_tail.as_deref(), Some(tail), "{tail}");
        }

        let padded_three_digit_min = decode("MECP/1/S01 @6:005pax").unwrap();
        assert_eq!(padded_three_digit_min.person_count, Some(5));
        assert_eq!(padded_three_digit_min.display_tail.as_deref(), Some("@6:"));

        let longer_hour = decode("MECP/1/S01 006:30pax").unwrap();
        assert_eq!(longer_hour.person_count, Some(30));
        assert_eq!(longer_hour.display_tail.as_deref(), Some("006:"));

        let claimed = decode("MECP/1/S01 @6:30 pax").unwrap();
        assert_eq!(claimed.timestamp_hhmm.as_deref(), Some("0630"));
        assert_eq!(claimed.person_count, None);
        assert_eq!(claimed.display_tail.as_deref(), Some("pax"));

        let resumed_clock = decode("MECP/1/S01 @6:30 pax 2 pax").unwrap();
        assert_eq!(resumed_clock.timestamp_hhmm.as_deref(), Some("0630"));
        assert_eq!(resumed_clock.person_count, Some(2));
        assert_eq!(resumed_clock.display_tail.as_deref(), Some("pax"));

        let invalid_hour = decode("MECP/1/S01 @24:30pax").unwrap();
        assert_eq!(invalid_hour.person_count, Some(30));
        assert_eq!(invalid_hour.display_tail.as_deref(), Some("@24:"));

        let non_timestamp = decode("MECP/1/S01 id:30pax").unwrap();
        assert_eq!(non_timestamp.person_count, Some(30));
        assert_eq!(non_timestamp.display_tail.as_deref(), Some("id:"));
    }

    #[test]
    fn match_overlapping_earlier_claim_is_not_decoded() {
        let duration_in_ts = decode("MECP/2/R03 @14:30 min").unwrap();
        assert_eq!(duration_in_ts.timestamp_hhmm.as_deref(), Some("1430"));
        assert_eq!(duration_in_ts.eta_minutes, None);
        assert_eq!(duration_in_ts.display_tail.as_deref(), Some("min"));

        let pax_in_coords = decode("MECP/0/S01 47.3769,8.5417 pax").unwrap();
        assert_eq!(pax_in_coords.person_count, None);
        assert_eq!(
            pax_in_coords.display_tail.as_deref(),
            Some("47.3769,8.5417 pax")
        );

        let eta_in_designator = decode("MECP/2/U04 R03 eta 45").unwrap();
        assert_eq!(eta_in_designator.eta_minutes, None);
        assert_eq!(eta_in_designator.display_tail.as_deref(), Some("eta 45"));

        let unit_eta_in_designator = decode("MECP/2/U04 R03 eta 45min").unwrap();
        assert_eq!(unit_eta_in_designator.eta_minutes, None);
        assert_eq!(
            unit_eta_in_designator.display_tail.as_deref(),
            Some("eta 45min")
        );
    }

    #[test]
    fn characters_claimed_by_timestamp_are_not_decimal_or_clock_hour() {
        for (tail, timestamp, pax) in [
            ("@1430,4pax", "1430", 4),
            ("@14:30,4pax", "1430", 4),
            ("@6:12:12pax", "0612", 12),
        ] {
            let message = decode(&format!("MECP/1/S01 {tail}")).unwrap();
            assert_eq!(message.timestamp_hhmm.as_deref(), Some(timestamp), "{tail}");
            assert_eq!(message.person_count, Some(pax), "{tail}");
        }
        for tail in ["@1430,45min", "@6:12:45min"] {
            let message = decode(&format!("MECP/2/R03 {tail}")).unwrap();
            assert_eq!(message.eta_minutes, Some(45), "{tail}");
        }
    }

    #[test]
    fn claimed_position_or_callsign_is_not_decimal_or_clock_hour() {
        let after_position = decode("MECP/0/M01 47.3769,8.5417,4pax").unwrap();
        assert_eq!(after_position.person_count, Some(4));
        assert_eq!(
            after_position.display_tail.as_deref(),
            Some("47.3769,8.5417,")
        );

        let position_first = decode("MECP/0/P05 @6:30.5,8.5").unwrap();
        assert_eq!(position_first.timestamp_hhmm, None);
        assert_eq!(position_first.display_tail.as_deref(), Some("@6:30.5,8.5"));

        let after_callsign = decode("MECP/3/L20 ~12:30pax").unwrap();
        assert_eq!(after_callsign.person_count, Some(30));
        assert_eq!(after_callsign.display_tail.as_deref(), Some("~12:"));
    }

    #[test]
    fn position_claim_ranges_signs_spacing_and_resumption() {
        for tail in [
            "-90.0, 180.0,4pax",
            "+90.0,-180.0,4pax",
            "91.0,8.5 47.3,8.5,4pax",
            "47.3,181.0 47.3,8.5,4pax",
            "1.2,x 47.3,8.5,4pax",
            "1.2.3,4.5,4pax",
            "+-47.3,8.5 47.3,8.5,4pax",
        ] {
            let message = decode(&format!("MECP/0/M01 {tail}")).unwrap();
            assert_eq!(message.person_count, Some(4), "{tail}");
        }

        for tail in [
            "91.0,8.5,4pax",
            "47.3,181.0,4pax",
            "47.3,  8.5,4pax",
            "+-47.3,8.5,4pax",
            "91.0,47.3,8.5,4pax",
        ] {
            let message = decode(&format!("MECP/0/M01 {tail}")).unwrap();
            assert_eq!(message.person_count, None, "{tail}");
        }
    }

    #[test]
    fn callsign_claim_length_slashes_boundaries_and_resumption() {
        for tail in [
            "~123456789/12:30pax",
            "~1234567890/12 ~12:30pax",
            "~ ~12:30pax",
            "~~AB ~12:30pax",
            "~A/ ~12:30pax",
            "~A/B/ ~12:30pax",
            "\u{2014}~12:30pax",
        ] {
            let message = decode(&format!("MECP/3/L20 {tail}")).unwrap();
            assert_eq!(message.person_count, Some(30), "{tail}");
        }

        for tail in [
            "~~12:30pax",
            "~1234567890/12:30pax",
            "~A/12 ~12:30pax",
            "~A//12:30pax",
            "\u{00E9}~12:30pax",
        ] {
            let message = decode(&format!("MECP/3/L20 {tail}")).unwrap();
            assert_eq!(message.person_count, None, "{tail}");
        }
    }

    #[test]
    fn bare_duration_ignores_following_claimed_position() {
        let after_comma = decode("MECP/2/R03 15,47.3769,8.5417").unwrap();
        assert_eq!(after_comma.eta_minutes, Some(15));
        assert_eq!(after_comma.display_tail.as_deref(), Some(",47.3769,8.5417"));

        let after_colon = decode("MECP/2/R03 15:30.5,8.5").unwrap();
        assert_eq!(after_colon.eta_minutes, Some(15));
        assert_eq!(after_colon.display_tail.as_deref(), Some(":30.5,8.5"));
    }

    #[test]
    fn whitespace_collapses_after_removal_and_keeps_following_word() {
        let only_ws = decode("MECP/1/S01 4pax\t@1430").unwrap();
        assert_eq!(only_ws.person_count, Some(4));
        assert_eq!(only_ws.timestamp_hhmm.as_deref(), Some("1430"));
        assert_eq!(only_ws.display_tail, None);

        let word = decode("MECP/1/S01 4pax\twater").unwrap();
        assert_eq!(word.person_count, Some(4));
        assert_eq!(word.display_tail.as_deref(), Some("water"));
    }

    #[test]
    fn timestamps_boundaries_formats_and_skipping() {
        let punctuated = decode("MECP/1/M01 arrived @1430.").unwrap();
        assert_eq!(punctuated.timestamp_hhmm.as_deref(), Some("1430"));
        assert_eq!(punctuated.display_tail.as_deref(), Some("arrived ."));

        let invalid = decode("MECP/3/R01 @2400 @1430").unwrap();
        assert_eq!(invalid.timestamp_hhmm.as_deref(), Some("1430"));
        assert_eq!(invalid.display_tail.as_deref(), Some("@2400"));

        let accepted = decode("MECP/0/M01 @1430 @en").unwrap();
        assert_eq!(accepted.timestamp_hhmm.as_deref(), Some("1430"));
        assert_eq!(accepted.display_tail.as_deref(), Some("@en"));

        assert_eq!(
            decode("MECP/3/L01 @123").unwrap().timestamp_hhmm.as_deref(),
            Some("0123")
        );
        assert_eq!(
            decode("MECP/3/L01 @230").unwrap().timestamp_hhmm.as_deref(),
            Some("0230")
        );
        assert_eq!(
            decode("MECP/2/T01 @6:30")
                .unwrap()
                .timestamp_hhmm
                .as_deref(),
            Some("0630")
        );
        assert_eq!(
            decode("MECP/3/L01 @2300")
                .unwrap()
                .timestamp_hhmm
                .as_deref(),
            Some("2300")
        );

        assert_eq!(
            decode("MECP/2/T05 @1430,")
                .unwrap()
                .timestamp_hhmm
                .as_deref(),
            Some("1430")
        );
        assert_eq!(decode("MECP/2/T05 meet@1430").unwrap().timestamp_hhmm, None);
        assert_eq!(decode("MECP/3/L06 @14300").unwrap().timestamp_hhmm, None);

        assert_eq!(
            decode("MECP/3/L06 @2460 @1400 @1530")
                .unwrap()
                .timestamp_hhmm
                .as_deref(),
            Some("1400")
        );
        for tail in ["@1460", "@9:60", "@24:00"] {
            assert_eq!(
                decode(&format!("MECP/3/L06 {tail}"))
                    .unwrap()
                    .timestamp_hhmm,
                None,
                "{tail}"
            );
        }
    }

    #[test]
    fn decode_keeps_string_longer_than_sender_byte_budget() {
        assert_eq!(MECP_MAX_UTF8_BYTES, 200);
        let tail = "A".repeat(MECP_MAX_UTF8_BYTES);
        let input = format!("MECP/0/M01 {tail}");
        let message = decode(&input).unwrap();
        assert_eq!(message.severity, MecpSeverity::Mayday);
        assert_eq!(message.codes, vec!["M01"]);
        assert_eq!(message.freetext.as_deref(), Some(tail.as_str()));
    }

    #[test]
    fn matches_vendored_upstream_conformance_suite() {
        let manifest_raw = include_str!("../../../fixtures/mecp/manifest.json");
        let manifest: Value = serde_json::from_str(manifest_raw).unwrap();
        assert_eq!(manifest["schemaVersion"].as_u64(), Some(2));

        let tests_raw = include_str!("../../../fixtures/mecp/tests.json");
        let vectors = serde_json::from_str::<Value>(tests_raw)
            .unwrap()
            .as_array()
            .unwrap()
            .clone();
        assert!(!vectors.is_empty());

        let handled_keys: BTreeSet<&str> = ["pax", "timestamp", "duration"].into_iter().collect();
        let undecoded_keys: BTreeSet<&str> =
            ["gps", "reference", "callsign", "language", "appDesignator"]
                .into_iter()
                .collect();

        for vector in &vectors {
            let title = vector["title"].as_str().unwrap();
            let input = vector["input"].as_str().unwrap();
            let expect = &vector["expect"];

            if expect.is_null() {
                assert_eq!(decode(input), None, "{title}");
                assert!(!matches_envelope(input), "{title}");
                continue;
            }

            let obj = expect.as_object().unwrap();
            for key in obj.keys() {
                assert!(
                    handled_keys.contains(key.as_str()) || undecoded_keys.contains(key.as_str()),
                    "{title}: unhandled expectation key {key}"
                );
            }

            assert!(matches_envelope(input), "{title}");
            let message = decode(input).unwrap_or_else(|| panic!("{title}: expected Some"));

            let expected_pax = obj.get("pax").and_then(Value::as_i64);
            let expected_ts = obj
                .get("timestamp")
                .and_then(Value::as_str)
                .map(|s| s.replace(':', ""));
            let expected_duration = obj.get("duration").and_then(Value::as_i64);

            assert_eq!(message.person_count, expected_pax, "{title}");
            assert_eq!(message.timestamp_hhmm, expected_ts, "{title}");
            assert_eq!(message.eta_minutes, expected_duration, "{title}");
        }
    }
}
