use std::f64::consts::TAU;

use super::dsp::{AudioCurves, Biquad, BiquadKind, WaveTableBank};
use super::plan::FastArp;
use super::tables::{
    DEFAULT_VOICE_INDEX, INSTRUMENT_COUNT, InstrumentRecipe, SynthConstants, Waveform,
    instrument_level, instrument_recipe,
};

#[derive(Debug, Clone)]
struct OscLayer {
    ratio: f64,
    normalized_level: f32,
    detune_ratio: f64,
    phase: f64,
    fm_phase: f64,
}

#[derive(Debug, Clone)]
pub struct ActiveVoice {
    pub mix_gain: f32,
    recipe: &'static InstrumentRecipe,
    harmonic_table: Option<&'static [f32]>,
    base_freq: f64,
    sample_rate: f64,
    end_sample: usize,
    stop_sample: usize,
    attack_samples: usize,
    peak_env: f64,
    sustain_env: f64,
    decay_coeff: f64,
    release_coeff: f64,

    elapsed_samples: usize,
    env_level: f64,
    layers: Vec<OscLayer>,
    trem_phase: f64,
    vib_phase: f64,
    partial_phase: f64,
    partial_env: f64,
    partial_coeff: f64,

    fast_arp: Option<FastArp>,
    glide_cents_start: f64,
    glide_samples: usize,
    bend_cents_current: f64,
    bend_coeff: f64,
    fm_coeff: f64,
    fm_depth_ratio: f64,

    main_filter: Option<Biquad>,
    bright_filter: Option<Biquad>,
    fade_bright_weight: f64,
    fade_sweep_coeff: f64,
    current_sweep_cutoff: f64,
    target_cutoff: f64,
    sweep_coeff: f64,

    noise_burst_filter: Option<Biquad>,
    noise_burst_env: f64,
    noise_burst_coeff: f64,
    noise_burst_cursor: usize,
    pitched_noise_acc_phase: f64,

    echo_buffer: Vec<f32>,
    echo_cursor: usize,
}

impl ActiveVoice {
    const REVERB_FLOOR: f64 = 0.0001;
    const ENV_FADE_TIME_CONSTANT: f64 = 0.01;
    const FILTER_SWEEP_UPDATE_MASK: usize = 31;
    const GLIDE_BASE_SECONDS: f64 = 0.072;
    const GLIDE_PER_SEMITONE: f64 = 0.008;
    const MAX_GLIDE_SECONDS: f64 = 0.16;
    const CENTS_PER_SEMITONE: f64 = 100.0;

    #[allow(clippy::too_many_arguments)]
    pub fn new(
        instrument: u8,
        pitch: u8,
        from_pitch: Option<u8>,
        fast_arp: Option<FastArp>,
        duration_seconds: f64,
        mix_gain: f32,
        phase_offset: f64,
        sample_rate: f64,
        noise_offset: usize,
    ) -> Self {
        let idx = usize::from(instrument);
        let clamped_instrument = if idx < INSTRUMENT_COUNT {
            idx
        } else {
            DEFAULT_VOICE_INDEX
        };
        let recipe = instrument_recipe(clamped_instrument);
        let harmonic_table = if matches!(recipe.waveform, Waveform::Harmonics(_)) {
            WaveTableBank::harmonic_table(clamped_instrument)
        } else {
            None
        };
        let base_freq = 440.0 * 2.0_f64.powf(f64::from(i32::from(pitch) - 69) / 12.0);
        let scaled_mix_gain = mix_gain * instrument_level(clamped_instrument);

        let duration = duration_seconds.max(0.001);
        let end_sec = if recipe.is_reverse {
            duration
        } else {
            (duration - (duration * 0.1).min(0.02)).max(0.03)
        };
        let release = f64::from(recipe.release);
        let echo_tail = if recipe.has_echo() {
            f64::from(recipe.echo_delay) * 6.0
        } else {
            0.0
        };
        let stop_sec = end_sec + release * 4.0 + 0.05 + echo_tail;

        let end_sample = ((end_sec * sample_rate).round() as usize).max(1);
        let stop_sample = ((stop_sec * sample_rate).round() as usize).max(end_sample + 1);

        let attack = f64::from(recipe.attack);
        let decay = f64::from(recipe.decay);
        let sustain_env = f64::from(recipe.sustain);
        let top_sec = attack.min(end_sec);
        let attack_samples = (top_sec * sample_rate).round() as usize;
        let peak_env = if attack > 0.0 {
            (top_sec / attack).min(1.0)
        } else {
            1.0
        };
        let env_level = if recipe.is_reverse {
            Self::REVERB_FLOOR
        } else if attack_samples == 0 {
            peak_env
        } else {
            0.0
        };
        let decay_coeff = AudioCurves::exp_target_coeff(decay / 3.0, sample_rate);
        let rel_constant = if recipe.is_reverse {
            Self::ENV_FADE_TIME_CONSTANT
        } else {
            (release / 3.0).max(0.0005)
        };
        let release_coeff = AudioCurves::exp_target_coeff(rel_constant, sample_rate);

        let total_weight = (1.0_f32
            + recipe
                .extra_oscillators
                .iter()
                .map(|extra| extra.level)
                .sum::<f32>())
        .max(1e-6);
        let initial_phase = phase_offset % 1.0;
        let mut layers = Vec::with_capacity(1 + recipe.extra_oscillators.len());
        layers.push(OscLayer {
            ratio: 1.0,
            normalized_level: 1.0 / total_weight,
            detune_ratio: 1.0,
            phase: initial_phase,
            fm_phase: initial_phase,
        });
        for extra in recipe.extra_oscillators {
            layers.push(OscLayer {
                ratio: f64::from(extra.ratio),
                normalized_level: extra.level / total_weight,
                detune_ratio: 2.0_f64.powf(f64::from(extra.detune_cents) / 1200.0),
                phase: initial_phase,
                fm_phase: initial_phase,
            });
        }

        let (glide_cents_start, glide_samples, bend_cents_current, bend_coeff) =
            if fast_arp.is_some() {
                (0.0, 0, 0.0, 0.0)
            } else if let Some(fp) = from_pitch
                && fp != pitch
            {
                let semis = i32::from(fp) - i32::from(pitch);
                let cents = f64::from(semis) * Self::CENTS_PER_SEMITONE;
                let g_time = (Self::GLIDE_BASE_SECONDS
                    + Self::GLIDE_PER_SEMITONE * f64::from(semis.abs()))
                .min(Self::MAX_GLIDE_SECONDS)
                .min(duration * 0.5);
                let g_samples = ((g_time * sample_rate).round() as usize).max(1);
                (cents, g_samples, 0.0, 0.0)
            } else if recipe.has_bend() {
                (
                    0.0,
                    0,
                    f64::from(recipe.bend_semitones) * Self::CENTS_PER_SEMITONE,
                    AudioCurves::exp_target_coeff(f64::from(recipe.bend_time) / 3.0, sample_rate),
                )
            } else {
                (0.0, 0, 0.0, 0.0)
            };

        let fm_coeff = if recipe.has_fm() {
            AudioCurves::exp_target_coeff(f64::from(recipe.fm_decay) / 3.0, sample_rate)
        } else {
            0.0
        };
        let fm_depth_ratio = f64::from(recipe.fm_index);

        let partial_env = if recipe.has_percussive_partial() {
            f64::from(recipe.partial_level)
        } else {
            0.0
        };
        let partial_coeff = if recipe.has_percussive_partial() {
            AudioCurves::exp_target_coeff(f64::from(recipe.partial_decay) / 3.0, sample_rate)
        } else {
            0.0
        };

        let lowpass_offset = if recipe.is_bandpass {
            0.0
        } else {
            SynthConstants::LOWPASS_OFFSET_HZ
        };
        let cut = (base_freq * f64::from(recipe.lowpass_multiplier) + lowpass_offset)
            .min(SynthConstants::LOWPASS_CEILING_HZ);
        let fade_sweep_coeff =
            AudioCurves::exp_target_coeff(f64::from(recipe.filter_env_time) / 3.0, sample_rate);

        let mut main_filter = None;
        let mut bright_filter = None;
        let mut current_sweep_cutoff = 0.0;
        if recipe.lowpass_multiplier > 0.0 {
            let kind = if recipe.is_bandpass {
                BiquadKind::Bandpass
            } else {
                BiquadKind::Lowpass
            };
            let q =
                f64::from(
                    recipe
                        .resonance
                        .unwrap_or(if recipe.is_bandpass { 1.0 } else { 0.7 }),
                );
            let opened = cut * (1.0 + f64::from(recipe.filter_env_amount));
            let bright_cut = opened.clamp(
                SynthConstants::MINIMUM_CUTOFF_HZ,
                SynthConstants::OPENED_LOWPASS_CEILING_HZ,
            );
            if recipe.filter_env_amount != 0.0 && recipe.uses_fade_sweep() {
                bright_filter = Some(Biquad::new(kind, bright_cut, q, sample_rate));
                main_filter = Some(Biquad::new(kind, cut, q, sample_rate));
            } else if recipe.filter_env_amount != 0.0 {
                current_sweep_cutoff = bright_cut;
                main_filter = Some(Biquad::new(kind, bright_cut, q, sample_rate));
            } else {
                main_filter = Some(Biquad::new(kind, cut, q, sample_rate));
            }
        }

        let (noise_burst_filter, noise_burst_env, noise_burst_coeff) = if recipe.has_noise_burst() {
            let nz_freq = (base_freq * f64::from(recipe.noise_filter_multiplier)).min(15_000.0);
            (
                Some(Biquad::new(BiquadKind::Bandpass, nz_freq, 0.8, sample_rate)),
                f64::from(recipe.noise_level),
                AudioCurves::exp_target_coeff(f64::from(recipe.noise_decay) / 3.0, sample_rate),
            )
        } else {
            (None, 0.0, 0.0)
        };

        let echo_buffer = if recipe.has_echo() {
            let delay_samples =
                ((f64::from(recipe.echo_delay) * sample_rate).round() as usize).max(1);
            vec![0.0_f32; delay_samples]
        } else {
            Vec::new()
        };

        Self {
            mix_gain: scaled_mix_gain,
            recipe,
            harmonic_table,
            base_freq,
            sample_rate,
            end_sample,
            stop_sample,
            attack_samples,
            peak_env,
            sustain_env,
            decay_coeff,
            release_coeff,
            elapsed_samples: 0,
            env_level,
            layers,
            trem_phase: 0.0,
            vib_phase: 0.0,
            partial_phase: 0.0,
            partial_env,
            partial_coeff,
            fast_arp,
            glide_cents_start,
            glide_samples,
            bend_cents_current,
            bend_coeff,
            fm_coeff,
            fm_depth_ratio,
            main_filter,
            bright_filter,
            fade_bright_weight: 1.0,
            fade_sweep_coeff,
            current_sweep_cutoff,
            target_cutoff: cut,
            sweep_coeff: fade_sweep_coeff,
            noise_burst_filter,
            noise_burst_env,
            noise_burst_coeff,
            noise_burst_cursor: noise_offset,
            pitched_noise_acc_phase: 0.0,
            echo_buffer,
            echo_cursor: 0,
        }
    }

    pub fn is_finished(&self) -> bool {
        self.elapsed_samples >= self.stop_sample
    }

    pub fn current_activity_estimate(&self) -> f32 {
        (self.env_level as f32) * self.mix_gain
    }

    pub fn next_sample(&mut self, noise: &[f32]) -> f32 {
        if self.is_finished() {
            return 0.0;
        }
        let idx = self.elapsed_samples;
        self.elapsed_samples += 1;

        let pitch_ratio = self.compute_pitch_ratio(idx);
        let mut signal = self.synthesize_source(pitch_ratio, noise);

        if self.noise_burst_env > 1e-6
            && let Some(filter) = &mut self.noise_burst_filter
        {
            let sample = if noise.is_empty() {
                0.0
            } else {
                let s = noise[self.noise_burst_cursor % noise.len()];
                self.noise_burst_cursor = self.noise_burst_cursor.wrapping_add(1);
                s
            };
            let filtered_noise = filter.process(sample);
            signal += filtered_noise * (self.noise_burst_env as f32);
            let target = if idx < self.end_sample {
                f64::from(self.recipe.noise_level) * 0.35
            } else {
                0.0
            };
            let coeff = if idx < self.end_sample {
                self.noise_burst_coeff
            } else {
                self.release_coeff
            };
            self.noise_burst_env += (target - self.noise_burst_env) * coeff;
        }

        if let (Some(bright), Some(main)) = (&mut self.bright_filter, &mut self.main_filter) {
            let bright_out = bright.process(signal);
            let dark_out = main.process(signal);
            let bw = self.fade_bright_weight as f32;
            signal = bright_out * bw + dark_out * (1.0 - bw);
            self.fade_bright_weight += (0.0 - self.fade_bright_weight) * self.fade_sweep_coeff;
        } else if let Some(main) = &mut self.main_filter {
            if self.recipe.filter_env_amount != 0.0 {
                self.current_sweep_cutoff +=
                    (self.target_cutoff - self.current_sweep_cutoff) * self.sweep_coeff;
                if (idx & Self::FILTER_SWEEP_UPDATE_MASK) == 0 {
                    let kind = if self.recipe.is_bandpass {
                        BiquadKind::Bandpass
                    } else {
                        BiquadKind::Lowpass
                    };
                    let q =
                        f64::from(self.recipe.resonance.unwrap_or(if self.recipe.is_bandpass {
                            1.0
                        } else {
                            0.7
                        }));
                    main.configure(kind, self.current_sweep_cutoff, q, self.sample_rate);
                }
            }
            signal = main.process(signal);
        }

        if self.recipe.drive > 0.0 {
            let norm = self.recipe.drive.tanh();
            if norm > 1e-6 {
                signal = (self.recipe.drive * signal).tanh() / norm;
            }
        }

        if self.recipe.has_tremolo() {
            self.trem_phase =
                (self.trem_phase + f64::from(self.recipe.tremolo_rate_hz) / self.sample_rate) % 1.0;
            let lfo = (TAU * self.trem_phase).sin() as f32;
            let half_depth = self.recipe.tremolo_depth * 0.5;
            signal *= (1.0 - half_depth) + half_depth * lfo;
        }

        let amp = self.advance_envelope(idx);
        let mut out_sample = signal * (amp as f32) * self.mix_gain;

        if !self.echo_buffer.is_empty() {
            let delayed = self.echo_buffer[self.echo_cursor];
            let wet = delayed * self.recipe.echo_feedback;
            out_sample += wet;
            self.echo_buffer[self.echo_cursor] = out_sample;
            self.echo_cursor = (self.echo_cursor + 1) % self.echo_buffer.len();
        }

        out_sample
    }

    fn compute_pitch_ratio(&mut self, idx: usize) -> f64 {
        let mut cents = 0.0;
        if let Some(fast_arp) = &self.fast_arp
            && !fast_arp.semitone_offsets.is_empty()
        {
            let elapsed_seconds = (idx as f64) / self.sample_rate;
            let raw_step = (elapsed_seconds / fast_arp.step_seconds).floor() as usize;
            let step_index = raw_step.min(SynthConstants::MAX_FAST_ARP_STEPS - 1);
            let semitones = fast_arp.semitone_offsets[step_index % fast_arp.semitone_offsets.len()];
            cents += f64::from(semitones) * Self::CENTS_PER_SEMITONE;
        } else if self.glide_samples > 0 {
            if idx < self.glide_samples {
                cents +=
                    self.glide_cents_start * (1.0 - (idx as f64) / (self.glide_samples as f64));
            }
        } else if self.bend_cents_current != 0.0 {
            cents += self.bend_cents_current;
            self.bend_cents_current += (0.0 - self.bend_cents_current) * self.bend_coeff;
        }

        if self.recipe.has_vibrato() {
            self.vib_phase =
                (self.vib_phase + f64::from(self.recipe.vibrato_rate_hz) / self.sample_rate) % 1.0;
            let t = (idx as f64) / self.sample_rate;
            let ramp_duration = f64::from(self.recipe.vibrato_delay) + 0.05;
            let depth_factor = if t < ramp_duration {
                t / ramp_duration.max(0.001)
            } else {
                1.0
            };
            cents += (TAU * self.vib_phase).sin()
                * f64::from(self.recipe.vibrato_depth_cents)
                * depth_factor;
        }

        if cents == 0.0 {
            1.0
        } else {
            2.0_f64.powf(cents / 1200.0)
        }
    }

    fn synthesize_source(&mut self, pitch_ratio: f64, noise: &[f32]) -> f32 {
        if self.recipe.is_pitched_noise {
            if noise.is_empty() {
                return 0.0;
            }
            let count = noise.len();
            let int_idx = (self.pitched_noise_acc_phase.floor() as usize) % count;
            let frac = (self.pitched_noise_acc_phase - self.pitched_noise_acc_phase.floor()) as f32;
            let s0 = noise[int_idx];
            let s1 = noise[(int_idx + 1) % count];
            self.pitched_noise_acc_phase += pitch_ratio;
            return s0 + (s1 - s0) * frac;
        }

        let has_fm = self.recipe.has_fm();
        let fm_ratio = f64::from(self.recipe.fm_ratio);
        let waveform = self.recipe.waveform;
        let harmonic_table = self.harmonic_table;
        let sample_rate = self.sample_rate;
        let base_freq = self.base_freq;
        let fm_depth = self.fm_depth_ratio;

        let mut sum = 0.0_f32;
        for layer in &mut self.layers {
            let layer_freq = base_freq * layer.ratio * layer.detune_ratio * pitch_ratio;
            let mut inst_freq = layer_freq;
            if has_fm {
                let mod_freq = base_freq * layer.ratio * fm_ratio;
                layer.fm_phase = wrapped_phase(layer.fm_phase + mod_freq / sample_rate);
                inst_freq += layer_freq * fm_depth * (TAU * layer.fm_phase).sin();
            }
            let dt = inst_freq / sample_rate;
            layer.phase = wrapped_phase(layer.phase + dt);
            sum +=
                WaveTableBank::oscillator_sample(layer.phase, dt.abs(), waveform, harmonic_table)
                    * layer.normalized_level;
        }

        if has_fm {
            let fm_target = f64::from(self.recipe.fm_index) * 0.15;
            self.fm_depth_ratio += (fm_target - self.fm_depth_ratio) * self.fm_coeff;
        }

        if self.recipe.has_percussive_partial() && self.partial_env > 1e-6 {
            let p_freq = self.base_freq * f64::from(self.recipe.partial_ratio);
            self.partial_phase = (self.partial_phase + p_freq / self.sample_rate) % 1.0;
            sum += ((TAU * self.partial_phase).sin() * self.partial_env) as f32;
            self.partial_env += (0.0 - self.partial_env) * self.partial_coeff;
        }

        sum
    }

    fn advance_envelope(&mut self, idx: usize) -> f64 {
        let current = self.env_level;
        if self.recipe.is_reverse {
            if idx < self.end_sample {
                let ratio = ((idx + 1) as f64) / (self.end_sample as f64);
                self.env_level = Self::REVERB_FLOOR.powf(1.0 - ratio);
            } else {
                self.env_level += (0.0 - self.env_level) * self.release_coeff;
            }
            return current;
        }

        if idx >= self.end_sample {
            self.env_level += (0.0 - self.env_level) * self.release_coeff;
        } else if idx < self.attack_samples {
            self.env_level = self.peak_env * ((idx + 1) as f64) / (self.attack_samples as f64);
        } else if self.sustain_env < 1.0 {
            self.env_level += (self.sustain_env - self.env_level) * self.decay_coeff;
        }
        current
    }
}

fn wrapped_phase(phase: f64) -> f64 {
    let mut wrapped = phase % 1.0;
    if wrapped < 0.0 {
        wrapped += 1.0;
    }
    wrapped
}
