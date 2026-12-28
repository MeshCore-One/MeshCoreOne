use std::collections::BTreeMap;

use super::error::MeshSeqCodecError;
use super::loudness::{build_waveform_bars, decode_waveform_bars_le, encode_waveform_bars_le};
use super::song::{MeshSeqDrumPattern, MeshSeqDrums, MeshSeqNote, MeshSeqSong, MeshSeqVoice};
use super::text::clean_mesh_seq_message;

pub const SUPPORTED_REVISION: u8 = 4;
pub const DEFAULT_SYNCHRONOUS_EVENT_CAP: usize = 65_535;
pub const WAVEFORM_BAR_COUNT: usize = 48;

const MAX_EVENTS_PER_VOICE: usize = 65_535;
const SPAN_SEMITONES: u8 = 29;
const MAX_MIDI_NOTE: u8 = 127;
const MAX_LOWEST_NOTE: u8 = MAX_MIDI_NOTE + 1 - SPAN_SEMITONES;
const REPEAT_CODE: u8 = 30;
const TIE_CODE: u8 = 31;
const CORE_VOICE_COUNT: usize = 2;
const MINIMUM_HEADER_BYTES: usize = 3;
const TEMPO_OFFSET: u16 = 40;
const DURATION_TABLE: [usize; 8] = [1, 2, 3, 4, 6, 8, 12, 16];

const EXT_ARRANGE: u8 = 1;
const EXT_VOICES: u8 = 2;
const EXT_LEVELS: u8 = 3;
const EXT_SOFT: u8 = 4;
const EXT_PICKUP: u8 = 5;
const EXT_GROUPS: u8 = 6;
const EXT_MESSAGE: u8 = 7;
const EXT_SWING: u8 = 8;
const EXT_GLIDE: u8 = 9;
const EXT_FAST: u8 = 10;

const CORE_VOICE_DEFAULTS: [(u8, u8); 2] = [(60, 81), (31, 38)];
const EXTRA_VOICE_DEFAULTS: [(u8, u8); 8] = [
    (60, 4),
    (48, 89),
    (60, 11),
    (60, 73),
    (48, 48),
    (60, 56),
    (28, 33),
    (48, 24),
];

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct MeshSeqSummaryRecord {
    pub canonical_text: String,
    pub payload_byte_count: u32,
    pub duration_seconds: f64,
    pub is_playable: bool,
    pub bpm: u16,
    pub meter_label: String,
    pub voice_count: u32,
    pub has_drums: bool,
    pub loop_by_default: bool,
    pub message: Option<String>,
    pub waveform_bars_f32_le: Vec<u8>,
}

impl MeshSeqSummaryRecord {
    pub fn decode_summary_bars(&self) -> Vec<f32> {
        decode_waveform_bars_le(&self.waveform_bars_f32_le)
    }
}

enum DecodeInternalError {
    Codec(MeshSeqCodecError),
    ExceededEventCap,
}

impl From<MeshSeqCodecError> for DecodeInternalError {
    fn from(err: MeshSeqCodecError) -> Self {
        Self::Codec(err)
    }
}

struct HeaderParse {
    song: MeshSeqSong,
    parts_flags: u8,
    body_start: usize,
}

#[derive(Default)]
struct PendingExtensions {
    levels: BTreeMap<usize, u8>,
    soft: BTreeMap<usize, MeshSeqDrumPattern>,
    groups: Vec<u16>,
    glide_mask: u16,
    fast_arps: Vec<(usize, u8)>,
}

pub fn decode_song(payload: &[u8]) -> Result<MeshSeqSong, MeshSeqCodecError> {
    match decode_internal(payload, None) {
        Ok(song) => Ok(song),
        Err(DecodeInternalError::Codec(err)) => Err(err),
        Err(DecodeInternalError::ExceededEventCap) => Err(MeshSeqCodecError::Damaged),
    }
}

pub fn decode_song_capped(
    payload: &[u8],
    max_total_expanded_events: usize,
) -> Result<MeshSeqSong, MeshSeqCodecError> {
    match decode_internal(payload, Some(max_total_expanded_events)) {
        Ok(song) => Ok(song),
        Err(DecodeInternalError::Codec(err)) => Err(err),
        Err(DecodeInternalError::ExceededEventCap) => Err(MeshSeqCodecError::Damaged),
    }
}

pub fn decode_header_only(payload: &[u8]) -> Result<MeshSeqSong, MeshSeqCodecError> {
    let mut header = parse_header(payload)?;
    header.song.message = extract_title_message(payload);
    Ok(header.song)
}

pub fn decode_summary(
    payload: &[u8],
    canonical_text: &str,
) -> Result<MeshSeqSummaryRecord, MeshSeqCodecError> {
    match decode_internal(payload, Some(DEFAULT_SYNCHRONOUS_EVENT_CAP)) {
        Ok(song) => Ok(make_summary(&song, payload.len(), canonical_text)),
        Err(DecodeInternalError::Codec(err)) => Err(err),
        Err(DecodeInternalError::ExceededEventCap) => {
            let song = decode_header_only(payload)?;
            Ok(make_summary(&song, payload.len(), canonical_text))
        }
    }
}

pub fn make_summary(
    song: &MeshSeqSong,
    payload_byte_count: usize,
    canonical_text: &str,
) -> MeshSeqSummaryRecord {
    let active_voices = song.voices.iter().filter(|v| !v.notes.is_empty()).count();
    let has_drums = song.effective_drum_order().is_some();
    let bars = build_waveform_bars(song, WAVEFORM_BAR_COUNT);
    MeshSeqSummaryRecord {
        canonical_text: canonical_text.to_owned(),
        payload_byte_count: u32::try_from(payload_byte_count).unwrap_or(u32::MAX),
        duration_seconds: song.duration_seconds(),
        is_playable: song.is_playable(),
        bpm: song.bpm,
        meter_label: song.meter_display_string(),
        voice_count: u32::try_from(active_voices).unwrap_or(u32::MAX),
        has_drums,
        loop_by_default: song.loops_by_default(),
        message: song.message.clone(),
        waveform_bars_f32_le: encode_waveform_bars_le(&bars),
    }
}

pub fn extract_title_message(payload: &[u8]) -> Option<String> {
    let header = parse_header(payload).ok()?;
    if (header.parts_flags & 0x10) == 0 {
        return None;
    }
    let mut cursor = header.body_start;

    for voice_index in 0..CORE_VOICE_COUNT {
        if (header.parts_flags & (1 << voice_index)) == 0 {
            continue;
        }
        if cursor.checked_add(3)? > payload.len() {
            return None;
        }
        cursor += 2;
        let count = read_varint(payload, &mut cursor, payload.len()).ok()?;
        cursor = cursor
            .checked_add(count)
            .filter(|&end| end <= payload.len())?;
    }

    if (header.parts_flags & 0x04) != 0 {
        let mask = *payload.get(cursor)?;
        cursor += 1;
        let bytes_per_sound = header.song.pattern_steps().div_ceil(8);
        let skip = usize::try_from(mask.count_ones())
            .ok()?
            .checked_mul(bytes_per_sound)?;
        cursor = cursor
            .checked_add(skip)
            .filter(|&end| end <= payload.len())?;
    }

    while cursor < payload.len() {
        if cursor.checked_add(2)? > payload.len() {
            return None;
        }
        let kind = payload[cursor];
        cursor += 1;
        let length = read_varint(payload, &mut cursor, payload.len()).ok()?;
        let end = cursor.checked_add(length).filter(|&e| e <= payload.len())?;
        if kind == EXT_MESSAGE && length > 0 {
            return clean_mesh_seq_message(&payload[cursor..end]);
        }
        cursor = end;
    }
    None
}

fn decode_internal(
    bytes: &[u8],
    max_total_expanded_events: Option<usize>,
) -> Result<MeshSeqSong, DecodeInternalError> {
    let header = parse_header(bytes)?;
    let mut cursor = header.body_start;
    let mut song = header.song;
    let mut total_expanded_events = 0usize;

    for voice_index in 0..CORE_VOICE_COUNT {
        if (header.parts_flags & (1 << voice_index)) != 0 {
            song.voices[voice_index] = read_voice(
                bytes,
                &mut cursor,
                bytes.len(),
                &mut total_expanded_events,
                max_total_expanded_events,
            )?;
        }
    }

    let pattern_steps = song.pattern_steps();
    if (header.parts_flags & 0x04) != 0 {
        song.drums.patterns[0] = read_drum_pattern(bytes, &mut cursor, bytes.len(), pattern_steps)?;
    }

    if (header.parts_flags & 0x10) != 0 {
        parse_extensions(
            bytes,
            &mut cursor,
            &mut song,
            pattern_steps,
            &mut total_expanded_events,
            max_total_expanded_events,
        )?;
    } else if cursor < bytes.len() {
        return Err(MeshSeqCodecError::Damaged.into());
    }

    let total_steps = song.total_steps();
    if total_steps == 0 {
        return Err(MeshSeqCodecError::Damaged.into());
    }
    let straight_seconds = (total_steps as f64) * MeshSeqSong::SECONDS_PER_MINUTE
        / f64::from(song.bpm)
        / f64::from(song.steps_per_quarter);
    if !straight_seconds.is_finite() || straight_seconds > MeshSeqSong::MAX_SEQUENCE_SECONDS {
        return Err(MeshSeqCodecError::Damaged.into());
    }

    Ok(song)
}

fn parse_header(bytes: &[u8]) -> Result<HeaderParse, MeshSeqCodecError> {
    if bytes.len() < MINIMUM_HEADER_BYTES {
        return Err(MeshSeqCodecError::Damaged);
    }
    let rev = bytes[0] >> 4;
    let spq = bytes[0] & 0x0F;
    if spq == 0 {
        return Err(MeshSeqCodecError::Damaged);
    }
    if rev > SUPPORTED_REVISION {
        return Err(MeshSeqCodecError::Unsupported);
    }
    if rev < SUPPORTED_REVISION {
        return Err(MeshSeqCodecError::Damaged);
    }

    let bpm = u16::from(bytes[1]) + TEMPO_OFFSET;
    let parts = bytes[2];
    let drum_bars = usize::from((parts >> 5) & 3) + 1;
    let has_loop_flag = (parts & 0x80) != 0;
    let mut cursor = MINIMUM_HEADER_BYTES;
    let mut custom_bar_steps = None;
    if (parts & 0x08) != 0 {
        let &bar_byte = bytes.get(cursor).ok_or(MeshSeqCodecError::Damaged)?;
        if bar_byte == 0 {
            return Err(MeshSeqCodecError::Damaged);
        }
        custom_bar_steps = Some(bar_byte);
        cursor += 1;
    }

    let initial_voices = CORE_VOICE_DEFAULTS
        .iter()
        .map(|&(lowest, inst)| MeshSeqVoice::new(lowest, inst))
        .collect();
    let song = MeshSeqSong {
        steps_per_quarter: spq,
        bpm,
        custom_bar_steps,
        has_loop_flag,
        pickup_steps: None,
        swing_amount: 0,
        swing_sixteenths: false,
        message: None,
        voices: initial_voices,
        voice_groups: Vec::new(),
        drums: MeshSeqDrums::with_bars(drum_bars),
    };
    Ok(HeaderParse {
        song,
        parts_flags: parts,
        body_start: cursor,
    })
}

fn read_varint(bytes: &[u8], cursor: &mut usize, limit: usize) -> Result<usize, MeshSeqCodecError> {
    if *cursor >= limit {
        return Err(MeshSeqCodecError::Damaged);
    }
    let first = bytes[*cursor];
    *cursor += 1;
    if (first & 0x80) == 0 {
        return Ok(usize::from(first));
    }
    if *cursor >= limit {
        return Err(MeshSeqCodecError::Damaged);
    }
    let second = bytes[*cursor];
    *cursor += 1;
    if (second & 0x80) != 0 {
        return Err(MeshSeqCodecError::Damaged);
    }
    Ok(usize::from(first & 0x7F) | (usize::from(second) << 7))
}

fn read_voice(
    bytes: &[u8],
    cursor: &mut usize,
    limit: usize,
    total_expanded_events: &mut usize,
    max_total_expanded_events: Option<usize>,
) -> Result<MeshSeqVoice, DecodeInternalError> {
    if cursor.checked_add(3).is_none_or(|end| end > limit) {
        return Err(MeshSeqCodecError::Damaged.into());
    }
    let lowest = bytes[*cursor];
    let instrument = bytes[*cursor + 1] & 0x7F;
    *cursor += 2;
    if lowest > MAX_LOWEST_NOTE {
        return Err(MeshSeqCodecError::Damaged.into());
    }
    let event_byte_count = read_varint(bytes, cursor, limit)?;
    let end = cursor
        .checked_add(event_byte_count)
        .filter(|&e| e <= limit)
        .ok_or(MeshSeqCodecError::Damaged)?;

    let mut events: Vec<(u8, usize)> = Vec::new();
    let mut j = *cursor;
    while j < end {
        let byte = bytes[j];
        let code = byte >> 3;
        let duration_index = usize::from(byte & 0x07);
        j += 1;
        if code == REPEAT_CODE {
            if j >= end {
                return Err(MeshSeqCodecError::Damaged.into());
            }
            let y = bytes[j];
            j += 1;
            let (count, distance) = if (y & 0x80) != 0 {
                if j >= end {
                    return Err(MeshSeqCodecError::Damaged.into());
                }
                let z = bytes[j];
                j += 1;
                (
                    ((duration_index << 6) | (usize::from(y >> 1) & 63)) + 2,
                    ((usize::from(y & 1) << 8) | usize::from(z)) + 1,
                )
            } else {
                (
                    ((duration_index << 1) | usize::from((y >> 6) & 1)) + 2,
                    usize::from(y & 63) + 1,
                )
            };
            let from_index = events
                .len()
                .checked_sub(distance)
                .ok_or(MeshSeqCodecError::Damaged)?;
            if events.len().saturating_add(count) > MAX_EVENTS_PER_VOICE {
                return Err(MeshSeqCodecError::Damaged.into());
            }
            if let Some(max_total) = max_total_expanded_events
                && total_expanded_events.saturating_add(count) > max_total
            {
                return Err(DecodeInternalError::ExceededEventCap);
            }
            events.reserve(count);
            for q in 0..count {
                let ev = events[from_index + q];
                events.push(ev);
            }
            *total_expanded_events += count;
        } else {
            if events.len().saturating_add(1) > MAX_EVENTS_PER_VOICE {
                return Err(MeshSeqCodecError::Damaged.into());
            }
            if let Some(max_total) = max_total_expanded_events
                && total_expanded_events.saturating_add(1) > max_total
            {
                return Err(DecodeInternalError::ExceededEventCap);
            }
            events.push((code, DURATION_TABLE[duration_index]));
            *total_expanded_events += 1;
        }
    }
    *cursor = end;

    let mut notes: Vec<MeshSeqNote> = Vec::new();
    let mut current_step = 0usize;
    let mut has_last_note = false;
    for &(code, steps) in &events {
        if code == TIE_CODE {
            if has_last_note && let Some(last) = notes.last_mut() {
                last.length_steps = last.length_steps.saturating_add(steps);
            }
        } else if code > 0 {
            notes.push(MeshSeqNote {
                start_step: current_step,
                length_steps: steps,
                pitch: lowest + code - 1,
            });
            has_last_note = true;
        } else {
            has_last_note = false;
        }
        current_step = current_step.saturating_add(steps);
    }
    let last_note_end = notes
        .iter()
        .map(|n| n.start_step.saturating_add(n.length_steps))
        .max()
        .unwrap_or(0);
    let end_step = if current_step > last_note_end {
        current_step
    } else {
        0
    };
    Ok(MeshSeqVoice {
        lowest_note: lowest,
        instrument,
        notes,
        end_step,
        level: None,
        glide: false,
        fast_arp_ms: None,
    })
}

fn read_drum_pattern(
    bytes: &[u8],
    cursor: &mut usize,
    limit: usize,
    pattern_steps: usize,
) -> Result<MeshSeqDrumPattern, MeshSeqCodecError> {
    if *cursor >= limit {
        return Err(MeshSeqCodecError::Damaged);
    }
    let mask = bytes[*cursor];
    *cursor += 1;
    let byte_count = pattern_steps.div_ceil(8);
    let mut hits_by_sound: [Vec<usize>; MeshSeqDrumPattern::SOUND_COUNT] = Default::default();
    for (sound, sound_hits) in hits_by_sound.iter_mut().enumerate() {
        if (mask & (1 << sound)) == 0 {
            continue;
        }
        let next_cursor = cursor
            .checked_add(byte_count)
            .filter(|&e| e <= limit)
            .ok_or(MeshSeqCodecError::Damaged)?;
        for step in 0..pattern_steps {
            if (bytes[*cursor + (step >> 3)] & (1 << (step & 7))) != 0 {
                sound_hits.push(step);
            }
        }
        *cursor = next_cursor;
    }
    Ok(MeshSeqDrumPattern { hits_by_sound })
}

fn parse_extensions(
    bytes: &[u8],
    cursor: &mut usize,
    song: &mut MeshSeqSong,
    pattern_steps: usize,
    total_expanded_events: &mut usize,
    max_total_expanded_events: Option<usize>,
) -> Result<(), DecodeInternalError> {
    let mut pending = PendingExtensions::default();
    let mut seen_known = [false; 11];

    while *cursor < bytes.len() {
        if cursor.checked_add(2).is_none_or(|e| e > bytes.len()) {
            return Err(MeshSeqCodecError::Damaged.into());
        }
        let kind = bytes[*cursor];
        *cursor += 1;
        if (EXT_ARRANGE..=EXT_FAST).contains(&kind) {
            if seen_known[usize::from(kind)] {
                return Err(MeshSeqCodecError::Damaged.into());
            }
            seen_known[usize::from(kind)] = true;
        }
        let block_length = read_varint(bytes, cursor, bytes.len())?;
        let end = cursor
            .checked_add(block_length)
            .filter(|&e| e <= bytes.len())
            .ok_or(MeshSeqCodecError::Damaged)?;

        if block_length > 0 {
            apply_extension_block(
                kind,
                bytes,
                *cursor,
                end,
                song,
                &mut pending,
                pattern_steps,
                total_expanded_events,
                max_total_expanded_events,
            )?;
        }
        *cursor = end;
    }

    finalize_extensions(pending, song);
    Ok(())
}

#[allow(clippy::too_many_arguments)]
fn apply_extension_block(
    kind: u8,
    bytes: &[u8],
    start: usize,
    end: usize,
    song: &mut MeshSeqSong,
    pending: &mut PendingExtensions,
    pattern_steps: usize,
    total_expanded_events: &mut usize,
    max_total_expanded_events: Option<usize>,
) -> Result<(), DecodeInternalError> {
    let block_length = end - start;
    match kind {
        EXT_ARRANGE => apply_arrange_block(bytes, start, end, pattern_steps, song)?,
        EXT_VOICES => apply_voices_block(
            bytes,
            start,
            end,
            song,
            total_expanded_events,
            max_total_expanded_events,
        )?,
        EXT_LEVELS => {
            for &byte in &bytes[start..end] {
                pending.levels.insert(usize::from(byte >> 4), byte & 15);
            }
        }
        EXT_SOFT => {
            let mut block_cursor = start;
            while block_cursor < end {
                let pattern_index = usize::from(bytes[block_cursor]);
                block_cursor += 1;
                let pattern = read_drum_pattern(bytes, &mut block_cursor, end, pattern_steps)?;
                pending.soft.insert(pattern_index, pattern);
            }
        }
        EXT_PICKUP => {
            let q = bytes[start];
            if q >= 1 && usize::from(q) < song.bar_steps() {
                song.pickup_steps = Some(q);
            }
        }
        EXT_GROUPS => {
            let mut block_cursor = start;
            while block_cursor + 1 < end {
                let mask =
                    u16::from(bytes[block_cursor]) | (u16::from(bytes[block_cursor + 1]) << 8);
                pending.groups.push(mask);
                block_cursor += 2;
            }
        }
        EXT_MESSAGE => {
            song.message = clean_mesh_seq_message(&bytes[start..end]);
        }
        EXT_SWING => {
            let amount = bytes[start];
            if amount > 0 {
                song.swing_amount = amount.min(MeshSeqSong::MAX_SWING);
                if block_length >= 2 && bytes[start + 1] == 1 {
                    song.swing_sixteenths = true;
                }
            }
        }
        EXT_GLIDE => {
            if block_length >= 2 {
                pending.glide_mask |= u16::from(bytes[start]) | (u16::from(bytes[start + 1]) << 8);
            }
        }
        EXT_FAST => {
            let mut block_cursor = start;
            while block_cursor + 1 < end {
                pending
                    .fast_arps
                    .push((usize::from(bytes[block_cursor]), bytes[block_cursor + 1]));
                block_cursor += 2;
            }
        }
        _ => {}
    }
    Ok(())
}

fn apply_arrange_block(
    bytes: &[u8],
    start: usize,
    end: usize,
    pattern_steps: usize,
    song: &mut MeshSeqSong,
) -> Result<(), MeshSeqCodecError> {
    let extra_count = usize::from(bytes[start]);
    if extra_count > MeshSeqSong::MAX_PATTERNS - 1 {
        return Err(MeshSeqCodecError::Damaged);
    }
    let mut block_cursor = start + 1;
    let mut extra_patterns = Vec::with_capacity(extra_count);
    for _ in 0..extra_count {
        extra_patterns.push(read_drum_pattern(
            bytes,
            &mut block_cursor,
            end,
            pattern_steps,
        )?);
    }
    let mut order = Vec::new();
    while block_cursor < end {
        let run_byte = bytes[block_cursor];
        block_cursor += 1;
        let pattern_index = usize::from(run_byte >> 5);
        let run_length = usize::from(run_byte & 31) + 1;
        let resolved = if pattern_index <= extra_count {
            pattern_index
        } else {
            0
        };
        order.extend(std::iter::repeat_n(resolved, run_length));
    }
    let primary = song.drums.patterns.first().cloned().unwrap_or_default();
    let mut all_patterns = Vec::with_capacity(1 + extra_patterns.len());
    all_patterns.push(primary);
    all_patterns.extend(extra_patterns);
    song.drums.patterns = all_patterns;
    song.drums.order = order;
    Ok(())
}

fn apply_voices_block(
    bytes: &[u8],
    start: usize,
    end: usize,
    song: &mut MeshSeqSong,
    total_expanded_events: &mut usize,
    max_total_expanded_events: Option<usize>,
) -> Result<(), DecodeInternalError> {
    let mask = bytes[start];
    let mut block_cursor = start + 1;
    for k in 0..8usize {
        if (mask & (1 << k)) == 0 {
            continue;
        }
        let voice_index = k + 2;
        while song.voices.len() <= voice_index {
            let idx = song.voices.len();
            let (lowest, inst) = EXTRA_VOICE_DEFAULTS[(idx - 2) % EXTRA_VOICE_DEFAULTS.len()];
            song.voices.push(MeshSeqVoice::new(lowest, inst));
        }
        song.voices[voice_index] = read_voice(
            bytes,
            &mut block_cursor,
            end,
            total_expanded_events,
            max_total_expanded_events,
        )?;
    }
    Ok(())
}

fn played_fast_arp_milliseconds(raw: u8) -> u16 {
    if raw == 0 {
        MeshSeqSong::DEFAULT_FAST_ARP_MS
    } else if u16::from(raw) < MeshSeqSong::MINIMUM_FAST_ARP_MS {
        MeshSeqSong::MINIMUM_FAST_ARP_MS
    } else {
        u16::from(raw)
    }
}

fn finalize_extensions(pending: PendingExtensions, song: &mut MeshSeqSong) {
    for (part, level) in pending.levels {
        if level >= MeshSeqSong::FULL_LEVEL {
            continue;
        }
        if part == 15 {
            song.drums.level = Some(level);
        } else if let Some(voice) = song.voices.get_mut(part) {
            voice.level = Some(level);
        }
    }

    let mut in_group = [false; MeshSeqSong::MAX_VOICES];
    let mut groups: Vec<Vec<usize>> = Vec::new();
    for mask in pending.groups {
        let mut members = Vec::new();
        for (k, slot) in in_group.iter().enumerate() {
            if (mask & (1 << k)) != 0
                && !*slot
                && song.voices.get(k).is_some_and(|v| !v.notes.is_empty())
            {
                members.push(k);
            }
        }
        if members.len() >= 2 {
            for &m in &members {
                in_group[m] = true;
            }
            groups.push(members);
        }
    }
    song.voice_groups = groups;

    for (k, voice) in song.voices.iter_mut().enumerate().take(16) {
        if (pending.glide_mask & (1 << k)) != 0 && !voice.notes.is_empty() {
            voice.glide = true;
        }
    }

    for (voice_index, step_ms) in pending.fast_arps {
        if let Some(first) = song
            .voice_groups
            .iter()
            .find(|group| group.contains(&voice_index))
            .and_then(|group| group.first().copied())
            && let Some(voice) = song.voices.get_mut(first)
            && voice.fast_arp_ms.is_none()
        {
            voice.fast_arp_ms = Some(played_fast_arp_milliseconds(step_ms));
        }
    }

    let mut soft_patterns = vec![MeshSeqDrumPattern::default(); song.drums.patterns.len()];
    for (pattern_index, raw_soft) in pending.soft {
        let Some(real_pattern) = song.drums.patterns.get(pattern_index) else {
            continue;
        };
        let mut filtered: [Vec<usize>; MeshSeqDrumPattern::SOUND_COUNT] = Default::default();
        for (sound, filtered_slot) in filtered.iter_mut().enumerate() {
            let valid = &real_pattern.hits_by_sound[sound];
            *filtered_slot = raw_soft.hits_by_sound[sound]
                .iter()
                .copied()
                .filter(|step| valid.contains(step))
                .collect();
        }
        soft_patterns[pattern_index] = MeshSeqDrumPattern {
            hits_by_sound: filtered,
        };
    }
    song.drums.soft_patterns = soft_patterns;
}
