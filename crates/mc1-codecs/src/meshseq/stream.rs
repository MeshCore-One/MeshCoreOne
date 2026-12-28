use super::drum::ActiveDrum;
use super::dsp::{AudioCurves, NoiseTable};
use super::plan::RenderPlan;
use super::song::MeshSeqDrumHit;
use super::tables::SynthConstants;
use super::voice::ActiveVoice;

struct ScheduledVoice {
    sample_index: i64,
    note_index: usize,
}

struct ScheduledDrum {
    sample_index: i64,
    hit: MeshSeqDrumHit,
}

pub struct SynthStream {
    pub plan: RenderPlan,
    sample_rate: f64,
    is_looping: bool,
    pub trim_gain: f32,
    pub apply_soft_clip: bool,

    is_finished: bool,
    rendered_frames: i64,

    noise_table: NoiseTable,
    max_output_frames: Option<i64>,
    tail_fade_frames: usize,
    timeline_sample: i64,
    active_voices: Vec<ActiveVoice>,
    active_drums: Vec<ActiveDrum>,
    noise_seed_counter: usize,
}

impl SynthStream {
    pub fn new(
        plan: RenderPlan,
        sample_rate: f64,
        looping: bool,
        trim_gain: f32,
        apply_soft_clip: bool,
        start_time_seconds: f64,
        max_output_seconds: Option<f64>,
    ) -> Self {
        let clamped_sr = sample_rate.max(8_000.0);
        let noise_table = NoiseTable::new(clamped_sr, true);
        let tail_fade_frames =
            ((SynthConstants::TAIL_FADE_SECONDS * clamped_sr).round() as usize).max(1);
        let max_output_frames =
            max_output_seconds.map(|secs| ((secs * clamped_sr).round() as i64).max(0));

        let (timeline_sample, is_finished) = if !plan.is_playable() || max_output_frames == Some(0)
        {
            (0, true)
        } else {
            let clamped_start = start_time_seconds.clamp(0.0, plan.pass_duration_seconds);
            ((clamped_start * clamped_sr).round() as i64, false)
        };

        Self {
            plan,
            sample_rate: clamped_sr,
            is_looping: looping,
            trim_gain,
            apply_soft_clip,
            is_finished,
            rendered_frames: 0,
            noise_table,
            max_output_frames,
            tail_fade_frames,
            timeline_sample,
            active_voices: Vec::new(),
            active_drums: Vec::new(),
            noise_seed_counter: 0,
        }
    }

    pub fn sample_rate(&self) -> f64 {
        self.sample_rate
    }

    pub fn is_looping(&self) -> bool {
        self.is_looping
    }

    pub fn set_looping(&mut self, looping: bool) {
        self.is_looping = looping;
    }

    pub fn is_finished(&self) -> bool {
        self.is_finished
    }

    pub fn rendered_frames(&self) -> i64 {
        self.rendered_frames
    }

    pub fn active_voice_count(&self) -> usize {
        self.active_voices.len()
    }

    pub fn active_drum_count(&self) -> usize {
        self.active_drums.len()
    }

    pub fn seek(&mut self, time_seconds: f64) {
        self.active_voices.clear();
        self.active_drums.clear();
        self.rendered_frames = 0;
        if !self.plan.is_playable() || self.max_output_frames == Some(0) {
            self.timeline_sample = 0;
            self.is_finished = true;
            return;
        }
        let clamped = time_seconds.clamp(0.0, self.plan.pass_duration_seconds);
        self.timeline_sample = (clamped * self.sample_rate).round() as i64;
        self.is_finished = false;
    }

    pub fn render_next_chunk(&mut self, frame_count: usize) -> Option<Vec<f32>> {
        if self.is_finished || frame_count == 0 {
            return None;
        }
        let mut buffer = vec![0.0_f32; frame_count];
        let written = self.render_chunk(&mut buffer);
        if written == 0 {
            return None;
        }
        buffer.truncate(written);
        Some(buffer)
    }

    pub fn render_chunk_f32_le(&mut self, frame_count: usize, looping: bool) -> Option<Vec<u8>> {
        self.set_looping(looping);
        if self.is_finished || frame_count == 0 {
            return None;
        }
        let mut buffer = vec![0.0_f32; frame_count];
        let written = self.render_chunk(&mut buffer);
        if written == 0 {
            return None;
        }
        let mut bytes = Vec::with_capacity(written * 4);
        for &sample in &buffer[..written] {
            bytes.extend_from_slice(&sample.to_le_bytes());
        }
        Some(bytes)
    }

    pub fn render_chunk(&mut self, buffer: &mut [f32]) -> usize {
        if self.is_finished || buffer.is_empty() {
            return 0;
        }

        let pass_samples =
            ((self.plan.pass_duration_seconds * self.sample_rate).round() as i64).max(1);
        let hard_end_sample = self.compute_hard_stop_sample(pass_samples);
        let mut frames_to_render = buffer.len();

        if let Some(hard_end) = hard_end_sample {
            let remaining = (hard_end - self.timeline_sample).max(0) as usize;
            frames_to_render = frames_to_render.min(remaining);
        }
        if let Some(max_frames) = self.max_output_frames {
            let remaining = (max_frames - self.rendered_frames).max(0) as usize;
            frames_to_render = frames_to_render.min(remaining);
        }

        if frames_to_render == 0 {
            self.is_finished = true;
            return 0;
        }

        let window_start = self.timeline_sample;
        let window_end = self.timeline_sample + (frames_to_render as i64);
        let (scheduled_voices, scheduled_drums) = self.collect_triggers(window_start, window_end);

        let mut voice_cursor = 0usize;
        let mut drum_cursor = 0usize;
        let drum_bus_gain = self.plan.drum_bus_gain;
        let trim_gain = self.trim_gain;
        let apply_soft_clip = self.apply_soft_clip;

        for (i, out_slot) in buffer.iter_mut().take(frames_to_render).enumerate() {
            let current_sample = window_start + (i as i64);

            while voice_cursor < scheduled_voices.len()
                && scheduled_voices[voice_cursor].sample_index <= current_sample
            {
                let note_index = scheduled_voices[voice_cursor].note_index;
                self.spawn_voice(note_index);
                voice_cursor += 1;
            }

            while drum_cursor < scheduled_drums.len()
                && scheduled_drums[drum_cursor].sample_index <= current_sample
            {
                let hit = scheduled_drums[drum_cursor].hit;
                self.spawn_drum(hit);
                drum_cursor += 1;
            }

            let noise = self.noise_table.samples();
            let mut voice_sum = 0.0_f32;
            self.active_voices.retain_mut(|voice| {
                voice_sum += voice.next_sample(noise);
                !voice.is_finished()
            });

            let mut drum_sum = 0.0_f32;
            self.active_drums.retain_mut(|drum| {
                drum_sum += drum.next_sample(noise);
                !drum.is_finished()
            });

            let mut mixed =
                (voice_sum + drum_sum * drum_bus_gain) * SynthConstants::OUTPUT_GAIN * trim_gain;
            if apply_soft_clip {
                mixed = AudioCurves::soft_clip(mixed);
            }
            if !mixed.is_finite() {
                mixed = 0.0;
            }
            if let Some(fade_factor) = self.stop_fade_factor(current_sample, i, hard_end_sample) {
                mixed *= fade_factor;
            }
            *out_slot = mixed;
        }

        self.timeline_sample = window_end;
        self.rendered_frames += frames_to_render as i64;

        let hit_cap = self
            .max_output_frames
            .is_some_and(|max_frames| self.rendered_frames >= max_frames);
        let hit_hard_end = hard_end_sample.is_some_and(|hard_end| self.timeline_sample >= hard_end);
        let natural_idle_end = !self.is_looping
            && self.timeline_sample >= pass_samples
            && self.active_voices.is_empty()
            && self.active_drums.is_empty();
        if hit_cap || hit_hard_end || natural_idle_end {
            self.is_finished = true;
        }

        frames_to_render
    }

    fn compute_hard_stop_sample(&self, pass_samples: i64) -> Option<i64> {
        if self.is_looping {
            return None;
        }
        let tail_extension =
            (SynthConstants::MAX_TAIL_EXTENSION_SECONDS * self.sample_rate).round() as i64;
        Some(pass_samples + tail_extension)
    }

    fn stop_fade_factor(
        &self,
        current_sample: i64,
        rendered_index: usize,
        hard_end_sample: Option<i64>,
    ) -> Option<f32> {
        let fade_frames = self.tail_fade_frames as i64;
        let mut factor: Option<f32> = None;
        if let Some(hard_end) = hard_end_sample {
            let dist = hard_end - current_sample;
            if dist <= fade_frames {
                factor = Some(((dist - 1).max(0) as f32) / (self.tail_fade_frames as f32));
            }
        }
        if let Some(max_frames) = self.max_output_frames {
            let dist = max_frames - (self.rendered_frames + rendered_index as i64);
            if dist <= fade_frames {
                let cap_factor = ((dist - 1).max(0) as f32) / (self.tail_fade_frames as f32);
                factor = Some(factor.map_or(cap_factor, |f| f.min(cap_factor)));
            }
        }
        factor
    }

    fn collect_triggers(
        &self,
        window_start: i64,
        window_end: i64,
    ) -> (Vec<ScheduledVoice>, Vec<ScheduledDrum>) {
        if !self.plan.is_playable() {
            return (Vec::new(), Vec::new());
        }
        let pass_duration = self.plan.pass_duration_seconds;
        let chunk_start_sec = (window_start as f64) / self.sample_rate;
        let chunk_end_sec = (window_end as f64) / self.sample_rate;
        let first_pass = ((chunk_start_sec / pass_duration).floor() as i64).max(0);
        let max_pass = if self.is_looping {
            first_pass.max(((chunk_end_sec - 1e-9).max(0.0) / pass_duration).floor() as i64)
        } else {
            0
        };
        if first_pass > max_pass {
            return (Vec::new(), Vec::new());
        }

        let mut voices = Vec::new();
        let mut drums = Vec::new();

        for pass_index in first_pass..=max_pass {
            let pass_start_sec = (pass_index as f64) * pass_duration;
            let local_start_sec = chunk_start_sec - pass_start_sec;
            let local_end_sec = chunk_end_sec - pass_start_sec;

            let target = (local_start_sec - 1e-6).max(0.0);
            let start_note_idx = self
                .plan
                .notes
                .partition_point(|n| n.start_seconds < target);
            for (offset, note) in self.plan.notes[start_note_idx..].iter().enumerate() {
                if note.start_seconds >= local_end_sec + 1e-6 {
                    break;
                }
                let event_sample =
                    ((pass_start_sec + note.start_seconds) * self.sample_rate).round() as i64;
                if event_sample >= window_start && event_sample < window_end {
                    voices.push(ScheduledVoice {
                        sample_index: event_sample,
                        note_index: start_note_idx + offset,
                    });
                }
            }

            let drum_step_range = self.plan.drum_step_range(local_start_sec, local_end_sec);
            if !drum_step_range.is_empty() {
                self.plan.song.for_each_drum_hit(drum_step_range, |hit| {
                    let hit_sec = pass_start_sec + self.plan.drum_hit_local_seconds(hit.step);
                    let event_sample = (hit_sec * self.sample_rate).round() as i64;
                    if event_sample >= window_start && event_sample < window_end {
                        drums.push(ScheduledDrum {
                            sample_index: event_sample,
                            hit,
                        });
                    }
                });
            }
        }

        voices.sort_by_key(|v| v.sample_index);
        drums.sort_by_key(|d| (d.sample_index, d.hit.sound));
        (voices, drums)
    }

    fn spawn_voice(&mut self, note_index: usize) {
        let Some(note) = self.plan.notes.get(note_index) else {
            return;
        };
        if self.active_voices.len() >= SynthConstants::MAX_ACTIVE_VOICES {
            let mut weakest_idx = 0usize;
            let mut weakest_amp = self.active_voices[0].current_activity_estimate();
            for (idx, voice) in self.active_voices.iter().enumerate().skip(1) {
                let amp = voice.current_activity_estimate();
                if amp < weakest_amp {
                    weakest_amp = amp;
                    weakest_idx = idx;
                }
            }
            self.active_voices.drain(weakest_idx..=weakest_idx);
        }

        self.noise_seed_counter = self.noise_seed_counter.wrapping_add(997) & 0xFFFF;
        let voice = ActiveVoice::new(
            note.instrument,
            note.pitch,
            note.from_pitch,
            note.fast_arp.clone(),
            note.duration_seconds,
            note.mix_gain,
            note.phase_offset,
            self.sample_rate,
            self.noise_seed_counter,
        );
        self.active_voices.push(voice);
    }

    fn spawn_drum(&mut self, hit: MeshSeqDrumHit) {
        if self.active_drums.len() >= SynthConstants::MAX_ACTIVE_DRUMS {
            let mut weakest_idx = 0usize;
            let mut weakest_amp = self.active_drums[0].current_activity_estimate();
            for (idx, drum) in self.active_drums.iter().enumerate().skip(1) {
                let amp = drum.current_activity_estimate();
                if amp < weakest_amp {
                    weakest_amp = amp;
                    weakest_idx = idx;
                }
            }
            self.active_drums.drain(weakest_idx..=weakest_idx);
        }

        self.noise_seed_counter = self.noise_seed_counter.wrapping_add(613) & 0xFFFF;
        let gain = if hit.is_soft {
            SynthConstants::SOFT_HIT_GAIN
        } else {
            1.0
        };
        let drum = ActiveDrum::new(hit.sound, gain, self.sample_rate, self.noise_seed_counter);
        self.active_drums.push(drum);
    }
}
