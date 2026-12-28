use std::collections::HashMap;
use std::f64::consts::{PI, TAU};
use std::sync::{Arc, Mutex, OnceLock};

pub use super::tables::Waveform;
use super::tables::{INSTRUMENT_COUNT, RECIPES, SynthConstants};

pub struct WaveTableBank;

impl WaveTableBank {
    pub const TABLE_SIZE: usize = 2048;
    const WEB_AUDIO_SAW_PHASE_OFFSET: f64 = 0.5;

    pub fn harmonic_table(instrument: usize) -> Option<&'static [f32]> {
        static TABLES: OnceLock<Vec<Option<Vec<f32>>>> = OnceLock::new();
        let tables = TABLES.get_or_init(|| {
            let two_pi_over_n = 2.0 * std::f32::consts::PI / (Self::TABLE_SIZE as f32);
            let mut result = Vec::with_capacity(INSTRUMENT_COUNT);
            for recipe in &RECIPES {
                let Waveform::Harmonics(amplitudes) = recipe.waveform else {
                    result.push(None);
                    continue;
                };
                let mut table = vec![0.0_f32; Self::TABLE_SIZE + 1];
                let mut peak = 0.0_f32;
                for (sample_index, slot) in table.iter_mut().take(Self::TABLE_SIZE).enumerate() {
                    let base_angle = (sample_index as f32) * two_pi_over_n;
                    let mut sum = 0.0_f32;
                    for (harmonic_offset, &amplitude) in amplitudes.iter().enumerate() {
                        if amplitude != 0.0 {
                            sum += amplitude * (((harmonic_offset + 1) as f32) * base_angle).sin();
                        }
                    }
                    *slot = sum;
                    peak = peak.max(sum.abs());
                }
                if peak > 0.0 {
                    let scale = 1.0 / peak;
                    for slot in table.iter_mut().take(Self::TABLE_SIZE) {
                        *slot *= scale;
                    }
                }
                table[Self::TABLE_SIZE] = table[0];
                result.push(Some(table));
            }
            result
        });
        tables.get(instrument).and_then(|opt| opt.as_deref())
    }

    pub fn oscillator_sample(
        phase: f64,
        phase_increment: f64,
        waveform: Waveform,
        harmonic_table: Option<&[f32]>,
    ) -> f32 {
        match waveform {
            Waveform::Sine => (TAU * phase).sin() as f32,
            Waveform::Triangle => {
                let t = if phase < 0.5 {
                    4.0 * phase - 1.0
                } else {
                    3.0 - 4.0 * phase
                };
                t as f32
            }
            Waveform::Sawtooth => {
                let shifted = phase + Self::WEB_AUDIO_SAW_PHASE_OFFSET;
                let wrapped = if shifted >= 1.0 {
                    shifted - 1.0
                } else {
                    shifted
                };
                let sample = 2.0 * wrapped - 1.0 - Self::poly_blep(wrapped, phase_increment);
                sample as f32
            }
            Waveform::Square => {
                let mut sample = if phase < 0.5 { 1.0 } else { -1.0 };
                sample += Self::poly_blep(phase, phase_increment);
                let shifted = phase + 0.5;
                let half_phase = if shifted >= 1.0 {
                    shifted - 1.0
                } else {
                    shifted
                };
                sample -= Self::poly_blep(half_phase, phase_increment);
                sample as f32
            }
            Waveform::Harmonics(_) => {
                let Some(table) = harmonic_table.filter(|t| t.len() > Self::TABLE_SIZE) else {
                    return (TAU * phase).sin() as f32;
                };
                let scaled = phase * (Self::TABLE_SIZE as f64);
                let idx = scaled.floor() as isize;
                let frac = (scaled - (idx as f64)) as f32;
                let clamped = (idx as usize) & (Self::TABLE_SIZE - 1);
                table[clamped] + (table[clamped + 1] - table[clamped]) * frac
            }
        }
    }

    fn poly_blep(phase: f64, dt: f64) -> f64 {
        if dt <= 0.0 || dt >= 0.5 {
            return 0.0;
        }
        if phase < dt {
            let x = phase / dt;
            return x + x - x * x - 1.0;
        }
        if phase > 1.0 - dt {
            let x = (phase - 1.0) / dt;
            return x * x + x + x + 1.0;
        }
        0.0
    }
}

type NoiseCache = Mutex<HashMap<(usize, bool), Arc<[f32]>>>;

pub struct NoiseTable {
    samples: Arc<[f32]>,
}

impl NoiseTable {
    const DETERMINISTIC_SEED: u64 = 12_345;
    const RUNTIME_SEED: u64 = 67_891;

    pub fn new(sample_rate: f64, deterministic: bool) -> Self {
        let length =
            ((sample_rate * if deterministic { 2.0 } else { 1.0 }).round() as usize).max(1);
        static CACHE: OnceLock<NoiseCache> = OnceLock::new();
        let cache = CACHE.get_or_init(|| Mutex::new(HashMap::new()));
        if let Ok(guard) = cache.lock()
            && let Some(cached) = guard.get(&(length, deterministic))
        {
            return Self {
                samples: Arc::clone(cached),
            };
        }
        let samples: Arc<[f32]> = Self::generate(length, deterministic).into();
        if let Ok(mut guard) = cache.lock() {
            guard.insert((length, deterministic), Arc::clone(&samples));
        }
        Self { samples }
    }

    pub fn deterministic_default() -> &'static [f32] {
        static DEFAULT_NOISE: OnceLock<Vec<f32>> = OnceLock::new();
        DEFAULT_NOISE.get_or_init(|| {
            let length = ((SynthConstants::DEFAULT_SAMPLE_RATE * 2.0).round() as usize).max(1);
            Self::generate(length, true)
        })
    }

    pub fn samples(&self) -> &[f32] {
        &self.samples
    }

    fn generate(length: usize, deterministic: bool) -> Vec<f32> {
        let mut buffer = vec![0.0_f32; length];
        let mut seed = if deterministic {
            Self::DETERMINISTIC_SEED
        } else {
            Self::RUNTIME_SEED
        };
        for slot in &mut buffer {
            seed = seed.wrapping_mul(1_103_515_245).wrapping_add(12_345) & 0x7FFF_FFFF;
            *slot = ((seed as f64) / (0x3FFF_FFFF_u32 as f64) - 1.0) as f32;
        }
        buffer
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum BiquadKind {
    Lowpass,
    Bandpass,
    Highpass,
}

#[derive(Debug, Clone, Copy)]
pub struct Biquad {
    b0: f64,
    b1: f64,
    b2: f64,
    a1: f64,
    a2: f64,
    x1: f64,
    x2: f64,
    y1: f64,
    y2: f64,
}

impl Biquad {
    const MINIMUM_FREQUENCY: f64 = 20.0;
    const NYQUIST_FRACTION: f64 = 0.45;
    const MINIMUM_DECIBEL_Q: f64 = -40.0;
    const MAXIMUM_DECIBEL_Q: f64 = 40.0;
    const MINIMUM_LINEAR_Q: f64 = 0.05;
    const DECIBEL_Q_DIVISOR: f64 = 20.0;

    pub fn new(kind: BiquadKind, frequency: f64, q: f64, sample_rate: f64) -> Self {
        let mut filter = Self {
            b0: 1.0,
            b1: 0.0,
            b2: 0.0,
            a1: 0.0,
            a2: 0.0,
            x1: 0.0,
            x2: 0.0,
            y1: 0.0,
            y2: 0.0,
        };
        filter.configure(kind, frequency, q, sample_rate);
        filter
    }

    pub fn configure(&mut self, kind: BiquadKind, frequency: f64, q: f64, sample_rate: f64) {
        let min_freq = Self::MINIMUM_FREQUENCY;
        let max_freq = (sample_rate * Self::NYQUIST_FRACTION).max(min_freq);
        let clamped_freq = frequency.clamp(min_freq, max_freq);
        let w0 = 2.0 * PI * clamped_freq / sample_rate;
        let cos_w0 = w0.cos();
        let sin_w0 = w0.sin();
        let alpha = match kind {
            BiquadKind::Lowpass | BiquadKind::Highpass => {
                let clamped_q = q.clamp(Self::MINIMUM_DECIBEL_Q, Self::MAXIMUM_DECIBEL_Q);
                sin_w0 / (2.0 * 10.0_f64.powf(clamped_q / Self::DECIBEL_Q_DIVISOR))
            }
            BiquadKind::Bandpass => sin_w0 / (2.0 * q.max(Self::MINIMUM_LINEAR_Q)),
        };
        let a0 = 1.0 + alpha;

        match kind {
            BiquadKind::Lowpass => {
                self.b0 = ((1.0 - cos_w0) * 0.5) / a0;
                self.b1 = (1.0 - cos_w0) / a0;
                self.b2 = self.b0;
            }
            BiquadKind::Highpass => {
                self.b0 = ((1.0 + cos_w0) * 0.5) / a0;
                self.b1 = -(1.0 + cos_w0) / a0;
                self.b2 = self.b0;
            }
            BiquadKind::Bandpass => {
                self.b0 = alpha / a0;
                self.b1 = 0.0;
                self.b2 = -alpha / a0;
            }
        }
        self.a1 = (-2.0 * cos_w0) / a0;
        self.a2 = (1.0 - alpha) / a0;
    }

    pub fn process(&mut self, input: f32) -> f32 {
        let x = f64::from(input);
        let y = self.b0 * x + self.b1 * self.x1 + self.b2 * self.x2
            - self.a1 * self.y1
            - self.a2 * self.y2;
        self.x2 = self.x1;
        self.x1 = x;
        self.y2 = self.y1;
        self.y1 = if y.is_finite() { y } else { 0.0 };
        self.y1 as f32
    }
}

pub struct AudioCurves;

impl AudioCurves {
    pub fn exp_target_coeff(time_constant: f64, sample_rate: f64) -> f64 {
        if time_constant <= 0.0 || sample_rate <= 0.0 {
            return 1.0;
        }
        1.0 - (-1.0 / (time_constant * sample_rate)).exp()
    }

    pub fn soft_clip(sample: f32) -> f32 {
        let clamped = sample.clamp(
            -SynthConstants::SOFT_CLIP_MAX_INPUT,
            SynthConstants::SOFT_CLIP_MAX_INPUT,
        );
        let mag = clamped.abs();
        if mag <= SynthConstants::SOFT_CLIP_THRESHOLD {
            return clamped;
        }
        let sign = if clamped < 0.0 { -1.0 } else { 1.0 };
        let shaped = SynthConstants::SOFT_CLIP_THRESHOLD
            + SynthConstants::SOFT_CLIP_RANGE
                * ((mag - SynthConstants::SOFT_CLIP_THRESHOLD) / SynthConstants::SOFT_CLIP_RANGE)
                    .tanh();
        sign * shaped
    }
}
