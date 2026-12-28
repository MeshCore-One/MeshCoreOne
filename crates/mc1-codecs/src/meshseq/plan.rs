use std::ops::Range;
use std::sync::Arc;

use super::chat::{MeshSeqPastedBody, parse_pasted_mesh_seq};
use super::decoder::decode_song;
use super::error::MeshSeqCodecError;
use super::song::MeshSeqSong;
use super::stream::SynthStream;
use super::tables::{SynthConstants, VOICE_PHASE_OFFSETS};

#[derive(Debug, Clone, PartialEq)]
pub struct FastArp {
    pub step_seconds: f64,
    pub semitone_offsets: Vec<i32>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct PlannedNote {
    pub start_seconds: f64,
    pub duration_seconds: f64,
    pub pitch: u8,
    pub from_pitch: Option<u8>,
    pub instrument: u8,
    pub phase_offset: f64,
    pub mix_gain: f32,
    pub fast_arp: Option<FastArp>,
}

#[derive(Debug, Clone)]
pub struct RenderPlan {
    pub song: MeshSeqSong,
    pub notes: Vec<PlannedNote>,
    pub swung_origin_steps: f64,
    pub pass_duration_seconds: f64,
    pub step_duration_seconds: f64,
    pub drum_bus_gain: f32,
}

#[derive(Debug, Clone)]
pub struct PreparedSynthPlan {
    pub plan: Arc<RenderPlan>,
    pub trim_gain: f32,
}

impl RenderPlan {
    const DRUM_WINDOW_ROUNDING_SLACK_STEPS: isize = 1;

    pub fn new(song: MeshSeqSong) -> Self {
        let step_sec = song.step_duration_seconds();
        let origin = song.swung_step(0);
        let total_steps = song.total_steps();
        let pass_duration_seconds = if total_steps > 0 {
            (song.swung_step(total_steps) - origin) * step_sec
        } else {
            0.0
        };
        let drum_bus_gain =
            SynthConstants::DRUM_LEVEL * (MeshSeqSong::level_gain(song.drums.level) as f32);

        let (bus_gain, voice_shares) = song.mix_factors();
        let fast_arps = song.fast_arp_group_map();
        let has_swing = song.swing_unit() > 0;

        let mut planned = Vec::new();
        for (voice_index, voice) in song.voices.iter().enumerate() {
            if fast_arps.suppressed_members.contains(&voice_index) {
                continue;
            }
            let voice_gain = (bus_gain
                * MeshSeqSong::level_gain(voice.level)
                * voice_shares[voice_index]) as f32;
            let phase_offset = VOICE_PHASE_OFFSETS.get(voice_index).copied().unwrap_or(0.0);

            if let Some(fast_group) = fast_arps.leaders.get(&voice_index) {
                let mut group_notes = Vec::new();
                for &member_index in &fast_group.members {
                    if let Some(member) = song.voices.get(member_index) {
                        group_notes.extend_from_slice(&member.notes);
                    }
                }
                let segments = MeshSeqSong::held_segments(&group_notes);
                let step_seconds = (f64::from(fast_group.step_ms)
                    / SynthConstants::MILLISECONDS_PER_SECOND)
                    .max(SynthConstants::MINIMUM_FAST_ARP_STEP_SECONDS);
                for segment in segments {
                    let Some(&base_pitch) = segment.pitches.first() else {
                        continue;
                    };
                    let start_sec = (song.swung_step(segment.start_step) - origin) * step_sec;
                    let dur_sec = if has_swing {
                        (song.swung_step(segment.start_step.saturating_add(segment.length_steps))
                            - song.swung_step(segment.start_step))
                            * step_sec
                    } else {
                        (segment.length_steps as f64) * step_sec
                    };
                    let offsets = segment
                        .pitches
                        .iter()
                        .map(|&p| i32::from(p) - i32::from(base_pitch))
                        .collect();
                    planned.push(PlannedNote {
                        start_seconds: start_sec,
                        duration_seconds: dur_sec
                            .max(SynthConstants::MINIMUM_FAST_ARP_STEP_SECONDS),
                        pitch: base_pitch,
                        from_pitch: None,
                        instrument: voice.instrument,
                        phase_offset,
                        mix_gain: voice_gain,
                        fast_arp: Some(FastArp {
                            step_seconds,
                            semitone_offsets: offsets,
                        }),
                    });
                }
                continue;
            }

            if voice.notes.is_empty() {
                continue;
            }
            let glides = song.glide_from_pitches(voice_index);

            for (note_index, note) in voice.notes.iter().enumerate() {
                let start_sec = (song.swung_step(note.start_step) - origin) * step_sec;
                let dur_sec = if has_swing {
                    (song.swung_step(note.start_step.saturating_add(note.length_steps))
                        - song.swung_step(note.start_step))
                        * step_sec
                } else {
                    (note.length_steps as f64) * step_sec
                };
                let from_pitch = glides.get(note_index).copied().flatten();
                planned.push(PlannedNote {
                    start_seconds: start_sec,
                    duration_seconds: dur_sec.max(SynthConstants::MINIMUM_FAST_ARP_STEP_SECONDS),
                    pitch: note.pitch,
                    from_pitch,
                    instrument: voice.instrument,
                    phase_offset,
                    mix_gain: voice_gain,
                    fast_arp: None,
                });
            }
        }

        planned.sort_by(|lhs, rhs| {
            lhs.start_seconds
                .total_cmp(&rhs.start_seconds)
                .then_with(|| lhs.pitch.cmp(&rhs.pitch))
        });

        Self {
            song,
            notes: planned,
            swung_origin_steps: origin,
            pass_duration_seconds,
            step_duration_seconds: step_sec,
            drum_bus_gain,
        }
    }

    pub fn pass_duration_seconds(&self) -> f64 {
        self.pass_duration_seconds
    }

    pub fn is_playable(&self) -> bool {
        self.pass_duration_seconds > 0.0
    }

    pub(crate) fn drum_step_range(
        &self,
        local_start_seconds: f64,
        local_end_seconds: f64,
    ) -> Range<usize> {
        let total_steps = self.song.total_steps();
        if total_steps == 0 || self.step_duration_seconds <= 0.0 {
            return 0..0;
        }
        let swung_start =
            local_start_seconds / self.step_duration_seconds + self.swung_origin_steps;
        let swung_end = local_end_seconds / self.step_duration_seconds + self.swung_origin_steps;
        let lower = ((swung_start - self.song.swing_offset_steps()).floor() as isize
            - Self::DRUM_WINDOW_ROUNDING_SLACK_STEPS)
            .max(0) as usize;
        let upper = ((swung_end.ceil() as isize) + Self::DRUM_WINDOW_ROUNDING_SLACK_STEPS)
            .clamp(0, total_steps as isize) as usize;
        if lower < upper { lower..upper } else { 0..0 }
    }

    pub(crate) fn drum_hit_local_seconds(&self, step: usize) -> f64 {
        (self.song.swung_step(step) - self.swung_origin_steps) * self.step_duration_seconds
    }

    pub fn estimate_headroom_gain(
        &self,
        sample_rate: f64,
        max_scan_seconds: f64,
        is_cancelled: impl Fn() -> bool,
    ) -> f32 {
        Self::estimate_headroom_gain_arc(
            Arc::new(self.clone()),
            sample_rate,
            max_scan_seconds,
            is_cancelled,
        )
    }

    fn estimate_headroom_gain_arc(
        plan: Arc<Self>,
        sample_rate: f64,
        max_scan_seconds: f64,
        is_cancelled: impl Fn() -> bool,
    ) -> f32 {
        if !plan.is_playable() || sample_rate <= 0.0 {
            return 1.0;
        }
        let scan_seconds = (plan.pass_duration_seconds
            + SynthConstants::MAX_TAIL_EXTENSION_SECONDS)
            .min(max_scan_seconds);
        let mut stream = SynthStream::new(
            plan,
            sample_rate,
            false,
            1.0,
            false,
            0.0,
            Some(scan_seconds),
        );

        let slice_frames = (sample_rate.round() as usize).max(1);
        let mut buffer = vec![0.0_f32; slice_frames];
        let mut peak = 0.0_f32;

        while !stream.is_finished() {
            if is_cancelled() {
                return 1.0;
            }
            let written = stream.render_chunk(&mut buffer);
            if written == 0 {
                break;
            }
            for &sample in &buffer[..written] {
                let magnitude = sample.abs();
                if magnitude > peak {
                    peak = magnitude;
                }
            }
        }

        let adjusted = peak * SynthConstants::HEADROOM_MARGIN;
        if adjusted > SynthConstants::HEADROOM_CEILING {
            SynthConstants::HEADROOM_CEILING / adjusted
        } else {
            1.0
        }
    }

    pub fn estimate_headroom_gain_default(&self) -> f32 {
        self.estimate_headroom_gain(
            SynthConstants::HEADROOM_SAMPLE_RATE,
            SynthConstants::MAX_HEADROOM_SCAN_SECONDS,
            || false,
        )
    }
}

impl PreparedSynthPlan {
    pub fn prepare_from_song(song: MeshSeqSong, is_cancelled: impl Fn() -> bool) -> Option<Self> {
        if is_cancelled() {
            return None;
        }
        let plan = Arc::new(RenderPlan::new(song));
        if !plan.is_playable() {
            return Some(Self {
                plan,
                trim_gain: 1.0,
            });
        }
        let trim_gain = RenderPlan::estimate_headroom_gain_arc(
            Arc::clone(&plan),
            SynthConstants::HEADROOM_SAMPLE_RATE,
            SynthConstants::MAX_HEADROOM_SCAN_SECONDS,
            &is_cancelled,
        );
        if is_cancelled() {
            return None;
        }
        Some(Self { plan, trim_gain })
    }

    pub fn prepare_from_payload(
        payload: &[u8],
        is_cancelled: impl Fn() -> bool,
    ) -> Result<Option<Self>, MeshSeqCodecError> {
        if is_cancelled() {
            return Ok(None);
        }
        let song = decode_song(payload)?;
        Ok(Self::prepare_from_song(song, is_cancelled))
    }

    pub fn prepare_from_text(text: &str, is_cancelled: impl Fn() -> bool) -> Option<Self> {
        if is_cancelled() {
            return None;
        }
        let MeshSeqPastedBody::Valid { raw_payload, .. } = parse_pasted_mesh_seq(text, None)?
        else {
            return None;
        };
        Self::prepare_from_payload(&raw_payload, is_cancelled)
            .ok()
            .flatten()
    }
}
