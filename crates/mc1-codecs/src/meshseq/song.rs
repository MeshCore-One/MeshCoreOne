use std::collections::{BTreeMap, BTreeSet};
use std::ops::Range;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct MeshSeqNote {
    pub start_step: usize,
    pub length_steps: usize,
    pub pitch: u8,
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct MeshSeqHeldSegment {
    pub start_step: usize,
    pub length_steps: usize,
    pub pitches: Vec<u8>,
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct MeshSeqVoice {
    pub lowest_note: u8,
    pub instrument: u8,
    pub notes: Vec<MeshSeqNote>,
    pub end_step: usize,
    pub level: Option<u8>,
    pub glide: bool,
    pub fast_arp_ms: Option<u16>,
}

impl MeshSeqVoice {
    pub fn new(lowest_note: u8, instrument: u8) -> Self {
        Self {
            lowest_note,
            instrument,
            notes: Vec::new(),
            end_step: 0,
            level: None,
            glide: false,
            fast_arp_ms: None,
        }
    }

    pub fn total_steps(&self) -> usize {
        let last_note_end = self
            .notes
            .iter()
            .map(|n| n.start_step.saturating_add(n.length_steps))
            .max()
            .unwrap_or(0);
        last_note_end.max(self.end_step)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct MeshSeqDrumHit {
    pub step: usize,
    pub sound: u8,
    pub is_soft: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Hash, Default)]
pub struct MeshSeqDrumPattern {
    pub hits_by_sound: [Vec<usize>; Self::SOUND_COUNT],
}

impl MeshSeqDrumPattern {
    pub const SOUND_COUNT: usize = 8;

    pub fn has_hits(&self, pattern_steps: usize) -> bool {
        self.hits_by_sound
            .iter()
            .any(|steps| steps.iter().any(|&step| step < pattern_steps))
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct MeshSeqDrums {
    pub bars: usize,
    pub patterns: Vec<MeshSeqDrumPattern>,
    pub soft_patterns: Vec<MeshSeqDrumPattern>,
    pub order: Vec<usize>,
    pub level: Option<u8>,
}

impl Default for MeshSeqDrums {
    fn default() -> Self {
        Self::with_bars(2)
    }
}

impl MeshSeqDrums {
    pub fn with_bars(bars: usize) -> Self {
        Self {
            bars,
            patterns: vec![MeshSeqDrumPattern::default()],
            soft_patterns: vec![MeshSeqDrumPattern::default()],
            order: Vec::new(),
            level: None,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FastArpGroup {
    pub step_ms: u16,
    pub members: Vec<usize>,
}

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct FastArpGroupMap {
    pub leaders: BTreeMap<usize, FastArpGroup>,
    pub suppressed_members: BTreeSet<usize>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MeshSeqSong {
    pub steps_per_quarter: u8,
    pub bpm: u16,
    pub custom_bar_steps: Option<u8>,
    pub has_loop_flag: bool,
    pub pickup_steps: Option<u8>,
    pub swing_amount: u8,
    pub swing_sixteenths: bool,
    pub message: Option<String>,
    pub voices: Vec<MeshSeqVoice>,
    pub voice_groups: Vec<Vec<usize>>,
    pub drums: MeshSeqDrums,
}

impl MeshSeqSong {
    pub const FULL_LEVEL: u8 = 15;
    pub const MAX_VOICES: usize = 10;
    pub const MAX_PATTERNS: usize = 8;
    pub const MAX_SWING: u8 = 100;
    pub const DEFAULT_FAST_ARP_MS: u16 = 20;
    pub const MINIMUM_FAST_ARP_MS: u16 = 10;
    pub const MAX_SEQUENCE_SECONDS: f64 = 600.0;
    pub const MIN_LOOP_SECONDS: f64 = 1.0;
    pub const SOFT_HIT_GAIN: f64 = 0.316_227_766_016_837_94;
    pub const STANDARD_BEATS_PER_BAR: usize = 4;
    pub const SECONDS_PER_MINUTE: f64 = 60.0;

    const TRIPLET_DIVISOR: usize = 3;
    const EIGHTH_SWING_SUBDIVISION: usize = 2;
    const SIXTEENTH_SWING_SUBDIVISION: usize = 4;
    const SWING_DIVISOR: f64 = 300.0;
    const METER_DENOMINATORS: [usize; 4] = [4, 8, 16, 32];
    const LEVEL_STEP_DB: f64 = 2.0;
    const DECIBEL_DIVISOR: f64 = 20.0;

    pub fn loops_by_default(&self) -> bool {
        self.has_loop_flag && self.duration_seconds() >= Self::MIN_LOOP_SECONDS
    }

    pub fn bar_steps(&self) -> usize {
        if let Some(custom) = self.custom_bar_steps
            && custom > 0
        {
            return usize::from(custom);
        }
        Self::STANDARD_BEATS_PER_BAR * usize::from(self.steps_per_quarter)
    }

    pub fn pattern_steps(&self) -> usize {
        self.drums.bars.saturating_mul(self.bar_steps())
    }

    pub fn lead_steps(&self) -> usize {
        let bar = self.bar_steps();
        match self.pickup_steps.map(usize::from) {
            Some(pickup) if pickup > 0 && pickup < bar => bar - pickup,
            _ => 0,
        }
    }

    pub fn effective_drum_order(&self) -> Option<Vec<usize>> {
        if self.drums.patterns.is_empty() {
            return None;
        }
        let pattern_steps = self.pattern_steps();
        let raw_order: &[usize] = if self.drums.order.is_empty() {
            &[0]
        } else {
            &self.drums.order
        };
        let pattern_count = self.drums.patterns.len();
        let clamped: Vec<usize> = raw_order
            .iter()
            .map(|&idx| if idx < pattern_count { idx } else { 0 })
            .collect();
        let mut checked = [false; Self::MAX_PATTERNS];
        let mut has_any_hit = false;
        for &idx in &clamped {
            if let Some(slot) = checked.get_mut(idx) {
                if *slot {
                    continue;
                }
                *slot = true;
            }
            if self.drums.patterns[idx].has_hits(pattern_steps) {
                has_any_hit = true;
                break;
            }
        }
        has_any_hit.then_some(clamped)
    }

    pub fn drum_total_steps(&self) -> usize {
        let Some(order) = self.effective_drum_order() else {
            return 0;
        };
        self.pattern_steps().saturating_mul(order.len())
    }

    pub fn total_steps(&self) -> usize {
        let max_voice = self
            .voices
            .iter()
            .map(MeshSeqVoice::total_steps)
            .max()
            .unwrap_or(0);
        self.drum_total_steps().max(max_voice)
    }

    pub fn step_duration_seconds(&self) -> f64 {
        if self.bpm == 0 || self.steps_per_quarter == 0 {
            return 0.0;
        }
        Self::SECONDS_PER_MINUTE / f64::from(self.bpm) / f64::from(self.steps_per_quarter)
    }

    pub fn duration_seconds(&self) -> f64 {
        let steps = self.total_steps();
        if steps == 0 {
            return 0.0;
        }
        (steps as f64) * self.step_duration_seconds()
    }

    pub fn is_playable(&self) -> bool {
        self.total_steps() > 0 && self.duration_seconds() > 0.0
    }

    pub fn meter_display_string(&self) -> String {
        let denom_base = Self::STANDARD_BEATS_PER_BAR * usize::from(self.steps_per_quarter);
        let steps = self.bar_steps();
        if denom_base > 0 {
            for denominator in Self::METER_DENOMINATORS {
                let scaled = steps.saturating_mul(denominator);
                if scaled.is_multiple_of(denom_base) {
                    return format!("{}/{}", scaled / denom_base, denominator);
                }
            }
        }
        format!("{steps}st")
    }

    pub fn swing_unit(&self) -> usize {
        let spq = usize::from(self.steps_per_quarter);
        if self.swing_amount == 0 || spq.is_multiple_of(Self::TRIPLET_DIVISOR) {
            return 0;
        }
        let divisor = if self.swing_sixteenths {
            Self::SIXTEENTH_SWING_SUBDIVISION
        } else {
            Self::EIGHTH_SWING_SUBDIVISION
        };
        if !spq.is_multiple_of(divisor) {
            return 0;
        }
        let unit = spq / divisor;
        if unit >= 1 { unit } else { 0 }
    }

    pub fn swing_offset_steps(&self) -> f64 {
        let unit = self.swing_unit();
        if unit == 0 {
            return 0.0;
        }
        (unit as f64) * f64::from(self.swing_amount.min(Self::MAX_SWING)) / Self::SWING_DIVISOR
    }

    pub fn swung_step(&self, step: usize) -> f64 {
        let unit = self.swing_unit();
        if unit == 0 {
            return step as f64;
        }
        let period = 2 * unit;
        let offset = self.swing_offset_steps();
        let pos_in_period = step.saturating_add(self.lead_steps()) % period;
        let unit_f = unit as f64;
        let pos_f = pos_in_period as f64;
        let delta = if pos_in_period <= unit {
            pos_f * (unit_f + offset) / unit_f
        } else {
            unit_f + offset + (pos_f - unit_f) * (unit_f - offset) / unit_f
        };
        (step as f64) + delta - pos_f
    }

    pub fn level_gain(level: Option<u8>) -> f64 {
        let Some(level) = level else {
            return 1.0;
        };
        if level >= Self::FULL_LEVEL {
            return 1.0;
        }
        10.0_f64.powf(
            -f64::from(Self::FULL_LEVEL - level) * Self::LEVEL_STEP_DB / Self::DECIBEL_DIVISOR,
        )
    }

    pub fn held_segments(notes: &[MeshSeqNote]) -> Vec<MeshSeqHeldSegment> {
        let mut events: Vec<(usize, i32, u8)> = Vec::with_capacity(notes.len() * 2);
        for note in notes {
            events.push((note.start_step, 1, note.pitch));
            events.push((
                note.start_step.saturating_add(note.length_steps),
                -1,
                note.pitch,
            ));
        }
        events.sort_by_key(|&(step, _, _)| step);

        let mut held: BTreeMap<u8, i32> = BTreeMap::new();
        let mut boundaries: Vec<(usize, Vec<u8>)> = Vec::new();
        let mut index = 0usize;
        while index < events.len() {
            let step = events[index].0;
            let mut struck = false;
            while index < events.len() && events[index].0 == step {
                let (_, delta, pitch) = events[index];
                *held.entry(pitch).or_insert(0) += delta;
                if delta > 0 {
                    struck = true;
                }
                index += 1;
            }
            let pitches: Vec<u8> = held
                .iter()
                .filter_map(|(&pitch, &count)| (count > 0).then_some(pitch))
                .collect();
            if let Some(last) = boundaries.last()
                && !struck
                && last.1 == pitches
            {
                continue;
            }
            boundaries.push((step, pitches));
        }

        if boundaries.len() < 2 {
            return Vec::new();
        }
        let mut segments = Vec::new();
        for pair in boundaries.windows(2) {
            let (curr_step, ref curr_pitches) = pair[0];
            let (next_step, _) = pair[1];
            if !curr_pitches.is_empty() && next_step > curr_step {
                segments.push(MeshSeqHeldSegment {
                    start_step: curr_step,
                    length_steps: next_step - curr_step,
                    pitches: curr_pitches.clone(),
                });
            }
        }
        segments
    }

    pub fn fast_arp_group_map(&self) -> FastArpGroupMap {
        let mut map = FastArpGroupMap::default();
        for group in &self.voice_groups {
            let Some(&first) = group.first() else {
                continue;
            };
            let Some(step_ms) = self.voices.get(first).and_then(|v| v.fast_arp_ms) else {
                continue;
            };
            map.leaders.insert(
                first,
                FastArpGroup {
                    step_ms,
                    members: group.clone(),
                },
            );
            for &member in group.iter().skip(1) {
                if member < self.voices.len() {
                    map.suppressed_members.insert(member);
                }
            }
        }
        map
    }

    pub fn mix_factors(&self) -> (f64, Vec<f64>) {
        let mut share = vec![1.0; self.voices.len()];
        let mut grouped = vec![false; self.voices.len()];
        let mut active_parts = 0usize;

        for group in &self.voice_groups {
            let active: Vec<usize> = group
                .iter()
                .copied()
                .filter(|&idx| self.voices.get(idx).is_some_and(|v| !v.notes.is_empty()))
                .collect();
            if active.len() < 2 {
                continue;
            }
            active_parts += 1;
            if let Some(&first) = group.first()
                && self
                    .voices
                    .get(first)
                    .is_some_and(|v| v.fast_arp_ms.is_some())
            {
                for voice_index in active {
                    share[voice_index] = if voice_index == first { 1.0 } else { 0.0 };
                    grouped[voice_index] = true;
                }
                continue;
            }
            let group_share = 1.0 / (active.len() as f64).sqrt();
            for voice_index in active {
                share[voice_index] = group_share;
                grouped[voice_index] = true;
            }
        }

        for (index, voice) in self.voices.iter().enumerate() {
            if !grouped[index] && !voice.notes.is_empty() {
                active_parts += 1;
            }
        }

        let bus_gain = if active_parts > 2 {
            (2.0 / (active_parts as f64)).sqrt()
        } else {
            1.0
        };
        (bus_gain, share)
    }

    pub fn glide_from_pitches(&self, voice_index: usize) -> Vec<Option<u8>> {
        let Some(voice) = self.voices.get(voice_index) else {
            return Vec::new();
        };
        if !voice.glide {
            return vec![None; voice.notes.len()];
        }
        voice
            .notes
            .iter()
            .enumerate()
            .map(|(index, note)| {
                if index == 0 {
                    return None;
                }
                let previous = voice.notes[index - 1];
                if previous.start_step.saturating_add(previous.length_steps) >= note.start_step
                    && previous.pitch != note.pitch
                {
                    Some(previous.pitch)
                } else {
                    None
                }
            })
            .collect()
    }

    pub fn for_each_drum_hit(
        &self,
        step_range: Range<usize>,
        mut body: impl FnMut(MeshSeqDrumHit),
    ) {
        let limit = step_range.end.min(self.total_steps());
        let start = step_range.start;
        let pattern_steps = self.pattern_steps();
        let Some(order) = self.effective_drum_order() else {
            return;
        };
        if start >= limit || pattern_steps == 0 || order.is_empty() {
            return;
        }

        let first_slot = start / pattern_steps;
        let last_slot = (limit - 1) / pattern_steps;
        for slot in first_slot..=last_slot {
            let slot_start = slot.saturating_mul(pattern_steps);
            let pattern_index = order[slot % order.len()];
            let Some(pattern) = self.drums.patterns.get(pattern_index) else {
                continue;
            };
            let soft_pattern = self.drums.soft_patterns.get(pattern_index);
            for sound in 0..MeshSeqDrumPattern::SOUND_COUNT {
                let steps = &pattern.hits_by_sound[sound];
                if steps.is_empty() {
                    continue;
                }
                let soft_steps = soft_pattern
                    .map(|p| p.hits_by_sound[sound].as_slice())
                    .unwrap_or(&[]);
                for &local_step in steps {
                    if local_step >= pattern_steps {
                        continue;
                    }
                    let global_step = slot_start.saturating_add(local_step);
                    if global_step >= start && global_step < limit {
                        body(MeshSeqDrumHit {
                            step: global_step,
                            sound: sound as u8,
                            is_soft: soft_steps.contains(&local_step),
                        });
                    }
                }
            }
        }
    }

    pub fn drum_events(&self, limit_steps: Option<usize>) -> Vec<MeshSeqDrumHit> {
        let target_steps =
            limit_steps.map_or_else(|| self.total_steps(), |limit| limit.min(self.total_steps()));
        let mut hits = Vec::new();
        self.for_each_drum_hit(0..target_steps, |hit| hits.push(hit));
        hits.sort_by_key(|hit| (hit.step, hit.sound));
        hits
    }
}
