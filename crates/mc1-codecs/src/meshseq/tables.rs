#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Waveform {
    Sine,
    Square,
    Sawtooth,
    Triangle,
    Harmonics(&'static [f32]),
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct ExtraOscillator {
    pub ratio: f32,
    pub level: f32,
    pub detune_cents: f32,
}

impl ExtraOscillator {
    pub const fn new(ratio: f32, level: f32, detune_cents: f32) -> Self {
        Self {
            ratio,
            level,
            detune_cents,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct InstrumentRecipe {
    pub waveform: Waveform,
    pub extra_oscillators: &'static [ExtraOscillator],
    pub attack: f32,
    pub decay: f32,
    pub sustain: f32,
    pub release: f32,
    pub lowpass_multiplier: f32,
    pub is_bandpass: bool,
    pub resonance: Option<f32>,
    pub filter_env_amount: f32,
    pub filter_env_time: f32,
    pub vibrato_rate_hz: f32,
    pub vibrato_depth_cents: f32,
    pub vibrato_delay: f32,
    pub tremolo_rate_hz: f32,
    pub tremolo_depth: f32,
    pub bend_semitones: f32,
    pub bend_time: f32,
    pub noise_level: f32,
    pub noise_decay: f32,
    pub noise_filter_multiplier: f32,
    pub fm_ratio: f32,
    pub fm_index: f32,
    pub fm_decay: f32,
    pub partial_ratio: f32,
    pub partial_level: f32,
    pub partial_decay: f32,
    pub drive: f32,
    pub echo_delay: f32,
    pub echo_feedback: f32,
    pub is_reverse: bool,
    pub is_pitched_noise: bool,
}

const DEFAULT_RECIPE: InstrumentRecipe = InstrumentRecipe {
    waveform: Waveform::Sawtooth,
    extra_oscillators: &[],
    attack: 0.005,
    decay: 0.3,
    sustain: 0.8,
    release: 0.1,
    lowpass_multiplier: 0.0,
    is_bandpass: false,
    resonance: None,
    filter_env_amount: 0.0,
    filter_env_time: 0.2,
    vibrato_rate_hz: 0.0,
    vibrato_depth_cents: 0.0,
    vibrato_delay: 0.0,
    tremolo_rate_hz: 0.0,
    tremolo_depth: 0.0,
    bend_semitones: 0.0,
    bend_time: 0.0,
    noise_level: 0.0,
    noise_decay: 0.0,
    noise_filter_multiplier: 0.0,
    fm_ratio: 0.0,
    fm_index: 0.0,
    fm_decay: 0.0,
    partial_ratio: 0.0,
    partial_level: 0.0,
    partial_decay: 0.0,
    drive: 0.0,
    echo_delay: 0.0,
    echo_feedback: 0.0,
    is_reverse: false,
    is_pitched_noise: false,
};

impl InstrumentRecipe {
    pub fn uses_fade_sweep(&self) -> bool {
        let effective_q = self
            .resonance
            .unwrap_or(if self.is_bandpass { 1.0 } else { 0.7 });
        self.filter_env_time < 0.4 && effective_q <= 1.0 && self.filter_env_amount > 0.0
    }

    pub fn has_vibrato(&self) -> bool {
        self.vibrato_rate_hz > 0.0 && self.vibrato_depth_cents != 0.0
    }

    pub fn has_tremolo(&self) -> bool {
        self.tremolo_rate_hz > 0.0 && self.tremolo_depth > 0.0
    }

    pub fn has_bend(&self) -> bool {
        self.bend_semitones != 0.0 && self.bend_time > 0.0
    }

    pub fn has_noise_burst(&self) -> bool {
        self.noise_level > 0.0
    }

    pub fn has_fm(&self) -> bool {
        self.fm_ratio > 0.0 && self.fm_index > 0.0
    }

    pub fn has_percussive_partial(&self) -> bool {
        self.partial_ratio > 0.0 && self.partial_level > 0.0
    }

    pub fn has_echo(&self) -> bool {
        self.echo_delay > 0.0 && self.echo_feedback > 0.0
    }
}

pub struct SynthConstants;

impl SynthConstants {
    pub const DEFAULT_SAMPLE_RATE: f64 = 44_100.0;
    pub const HEADROOM_SAMPLE_RATE: f64 = 16_000.0;
    pub const LOWPASS_CEILING_HZ: f64 = 16_000.0;
    pub const OPENED_LOWPASS_CEILING_HZ: f64 = 18_000.0;
    pub const LOWPASS_OFFSET_HZ: f64 = 300.0;
    pub const MINIMUM_CUTOFF_HZ: f64 = 20.0;
    pub const MAX_HEADROOM_SCAN_SECONDS: f64 = 30.0;
    pub const OUTPUT_GAIN: f32 = 1.4;
    pub const DRUM_LEVEL: f32 = 0.5;
    pub const SOFT_HIT_GAIN: f32 = 0.316_227_77;
    pub const HEADROOM_CEILING: f32 = 0.8;
    pub const HEADROOM_MARGIN: f32 = 1.12;
    pub const SOFT_CLIP_THRESHOLD: f32 = 0.8;
    pub const SOFT_CLIP_RANGE: f32 = 0.12;
    pub const SOFT_CLIP_MAX_INPUT: f32 = 2.0;
    pub const MAX_ACTIVE_VOICES: usize = 48;
    pub const MAX_ACTIVE_DRUMS: usize = 16;
    pub const TAIL_FADE_SECONDS: f64 = 0.005;
    pub const MAX_TAIL_EXTENSION_SECONDS: f64 = 2.0;
    pub const MINIMUM_FAST_ARP_STEP_SECONDS: f64 = 0.001;
    pub const MAX_FAST_ARP_STEPS: usize = 20_000;
    pub const MILLISECONDS_PER_SECOND: f64 = 1_000.0;
}

pub const DEFAULT_VOICE_INDEX: usize = 81;
pub const INSTRUMENT_COUNT: usize = 128;
pub const VOICE_PHASE_OFFSETS: [f64; 10] = [
    0.0, 0.5, 0.25, 0.75, 0.125, 0.625, 0.375, 0.875, 0.0625, 0.5625,
];

pub fn instrument_level(instrument: usize) -> f32 {
    INSTRUMENT_LEVELS
        .get(instrument)
        .copied()
        .unwrap_or(INSTRUMENT_LEVELS[DEFAULT_VOICE_INDEX])
}

pub fn instrument_recipe(instrument: usize) -> &'static InstrumentRecipe {
    RECIPES
        .get(instrument)
        .unwrap_or(&RECIPES[DEFAULT_VOICE_INDEX])
}

pub const INSTRUMENT_LEVELS: [f32; INSTRUMENT_COUNT] = [
    0.458, 0.488, 0.485, 0.596, 0.326, 0.352, 0.486, 0.323, 0.435, 0.495, 0.416, 0.398, 0.52,
    0.647, 0.52, 0.528, 0.256, 0.261, 0.33, 0.454, 0.336, 0.498, 0.327, 0.526, 0.488, 0.437, 0.404,
    0.409, 0.558, 0.278, 0.167, 0.564, 0.438, 0.328, 0.427, 0.262, 0.439, 0.37, 0.341, 0.297,
    0.297, 0.302, 0.333, 0.423, 0.433, 0.423, 0.366, 0.507, 0.769, 0.498, 0.446, 0.253, 0.587,
    0.367, 0.232, 1.191, 0.309, 0.311, 0.302, 1.015, 0.241, 0.595, 0.414, 0.534, 0.312, 0.312,
    0.295, 0.261, 0.339, 0.304, 0.319, 0.197, 0.212, 0.218, 0.223, 0.209, 0.21, 0.232, 0.197,
    0.202, 0.127, 0.22, 0.236, 0.169, 0.22, 0.216, 0.386, 0.439, 0.357, 0.435, 0.595, 0.52, 0.284,
    0.349, 0.339, 0.161, 0.356, 0.509, 0.382, 0.367, 0.559, 0.208, 0.192, 0.198, 0.372, 0.6, 0.473,
    0.437, 0.456, 0.458, 0.297, 0.352, 0.364, 0.73, 0.583, 0.723, 0.437, 0.508, 0.497, 0.63, 2.702,
    1.473, 0.63, 0.205, 0.375, 1.248, 0.889, 0.684,
];

pub static RECIPES: [InstrumentRecipe; INSTRUMENT_COUNT] = [
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.5, 0.33, 0.22, 0.15, 0.1, 0.07]),
        attack: 0.002,
        decay: 0.8,
        sustain: 0.0,
        release: 0.15,
        lowpass_multiplier: 8.0,
        filter_env_amount: 2.0,
        filter_env_time: 0.3,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.7, 0.5, 0.42, 0.33, 0.26, 0.2, 0.15]),
        extra_oscillators: &[ExtraOscillator::new(1.0, 0.3, 4.0)],
        attack: 0.002,
        decay: 0.5,
        sustain: 0.0,
        release: 0.1,
        lowpass_multiplier: 14.0,
        filter_env_amount: 2.0,
        filter_env_time: 0.15,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.6, 0.4, 0.3, 0.2]),
        extra_oscillators: &[ExtraOscillator::new(1.0, 0.5, 7.0)],
        attack: 0.002,
        decay: 0.9,
        sustain: 0.05,
        release: 0.15,
        lowpass_multiplier: 6.0,
        filter_env_amount: 3.0,
        filter_env_time: 0.25,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.6, 0.45, 0.3, 0.2, 0.12]),
        extra_oscillators: &[ExtraOscillator::new(1.0, 1.0, 24.0)],
        attack: 0.002,
        decay: 0.6,
        sustain: 0.0,
        release: 0.1,
        lowpass_multiplier: 9.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sine,
        extra_oscillators: &[ExtraOscillator::new(1.0, 0.4, 3.0)],
        attack: 0.002,
        decay: 1.1,
        sustain: 0.08,
        release: 0.2,
        tremolo_rate_hz: 4.5,
        tremolo_depth: 0.3,
        fm_ratio: 1.0,
        fm_index: 3.2,
        fm_decay: 0.45,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sine,
        extra_oscillators: &[ExtraOscillator::new(1.0, 0.6, 4.0)],
        attack: 0.002,
        decay: 0.9,
        sustain: 0.05,
        release: 0.2,
        fm_ratio: 14.0,
        fm_index: 1.6,
        fm_decay: 0.12,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[0.6, 1.0, 0.85, 0.7, 0.6, 0.5, 0.42, 0.36, 0.3, 0.25]),
        attack: 0.003,
        decay: 0.45,
        sustain: 0.0,
        release: 0.08,
        lowpass_multiplier: 14.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Square,
        attack: 0.001,
        decay: 0.22,
        sustain: 0.0,
        release: 0.04,
        lowpass_multiplier: 3.0,
        resonance: Some(7.0),
        filter_env_amount: 4.0,
        filter_env_time: 0.07,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sine,
        attack: 0.002,
        decay: 0.55,
        sustain: 0.0,
        release: 0.2,
        fm_ratio: 4.0,
        fm_index: 1.1,
        fm_decay: 0.3,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sine,
        extra_oscillators: &[
            ExtraOscillator::new(2.76, 0.5, 0.0),
            ExtraOscillator::new(5.4, 0.25, 0.0),
        ],
        attack: 0.001,
        decay: 0.9,
        sustain: 0.0,
        release: 0.3,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sine,
        extra_oscillators: &[ExtraOscillator::new(4.0, 0.3, 0.0)],
        attack: 0.001,
        decay: 0.45,
        sustain: 0.0,
        release: 0.15,
        partial_ratio: 8.0,
        partial_level: 0.25,
        partial_decay: 0.05,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sine,
        extra_oscillators: &[ExtraOscillator::new(4.0, 0.15, 0.0)],
        attack: 0.002,
        decay: 1.6,
        sustain: 0.0,
        release: 0.4,
        tremolo_rate_hz: 5.5,
        tremolo_depth: 0.55,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sine,
        extra_oscillators: &[
            ExtraOscillator::new(4.0, 0.4, 0.0),
            ExtraOscillator::new(10.0, 0.1, 0.0),
        ],
        attack: 0.001,
        decay: 0.25,
        sustain: 0.0,
        release: 0.1,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sine,
        extra_oscillators: &[
            ExtraOscillator::new(3.0, 0.5, 0.0),
            ExtraOscillator::new(6.0, 0.25, 0.0),
        ],
        attack: 0.001,
        decay: 0.12,
        sustain: 0.0,
        release: 0.06,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sine,
        extra_oscillators: &[
            ExtraOscillator::new(2.0, 0.6, 0.0),
            ExtraOscillator::new(3.0, 0.5, 0.0),
            ExtraOscillator::new(4.2, 0.4, 0.0),
            ExtraOscillator::new(5.4, 0.3, 0.0),
        ],
        attack: 0.002,
        decay: 2.0,
        sustain: 0.0,
        release: 0.6,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.7, 0.6, 0.5, 0.4, 0.3]),
        extra_oscillators: &[
            ExtraOscillator::new(1.0, 0.7, 6.0),
            ExtraOscillator::new(2.01, 0.4, 0.0),
        ],
        attack: 0.001,
        decay: 0.7,
        sustain: 0.0,
        release: 0.15,
        lowpass_multiplier: 10.0,
        filter_env_amount: 4.0,
        filter_env_time: 0.05,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 1.0, 0.8, 0.0, 0.6, 0.0, 0.0, 0.5]),
        attack: 0.005,
        decay: 0.1,
        sustain: 1.0,
        release: 0.05,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.8, 0.5]),
        attack: 0.003,
        decay: 0.1,
        sustain: 0.9,
        release: 0.04,
        partial_ratio: 3.0,
        partial_level: 0.9,
        partial_decay: 0.15,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 1.0, 1.0, 0.5, 0.8, 0.4, 0.3, 0.6]),
        attack: 0.004,
        decay: 0.1,
        sustain: 1.0,
        release: 0.06,
        tremolo_rate_hz: 6.5,
        tremolo_depth: 0.3,
        drive: 1.5,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.5, 1.0, 0.3, 0.7, 0.2, 0.5, 0.4]),
        extra_oscillators: &[
            ExtraOscillator::new(0.5, 0.6, 0.0),
            ExtraOscillator::new(2.0, 0.4, 0.0),
        ],
        attack: 0.08,
        decay: 0.3,
        sustain: 1.0,
        release: 0.5,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.8, 0.6, 0.5, 0.4, 0.3]),
        attack: 0.05,
        decay: 0.2,
        sustain: 0.9,
        release: 0.15,
        lowpass_multiplier: 4.0,
        tremolo_rate_hz: 4.0,
        tremolo_depth: 0.12,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        extra_oscillators: &[ExtraOscillator::new(1.0, 1.0, 10.0)],
        attack: 0.04,
        decay: 0.2,
        sustain: 0.9,
        release: 0.1,
        lowpass_multiplier: 5.0,
        tremolo_rate_hz: 6.0,
        tremolo_depth: 0.15,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[
            1.0, 0.95, 0.8, 0.7, 0.55, 0.45, 0.4, 0.3, 0.25, 0.2, 0.15,
        ]),
        attack: 0.025,
        decay: 0.2,
        sustain: 0.9,
        release: 0.08,
        lowpass_multiplier: 7.0,
        resonance: Some(2.5),
        vibrato_rate_hz: 5.0,
        vibrato_depth_cents: 12.0,
        vibrato_delay: 0.25,
        noise_level: 0.05,
        noise_decay: 0.3,
        noise_filter_multiplier: 4.0,
        drive: 1.5,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        extra_oscillators: &[
            ExtraOscillator::new(1.0, 1.0, -12.0),
            ExtraOscillator::new(2.0, 0.5, 8.0),
        ],
        attack: 0.03,
        decay: 0.2,
        sustain: 0.9,
        release: 0.1,
        lowpass_multiplier: 4.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Triangle,
        attack: 0.002,
        decay: 0.6,
        sustain: 0.0,
        release: 0.1,
        lowpass_multiplier: 4.0,
        filter_env_amount: 3.0,
        filter_env_time: 0.1,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        extra_oscillators: &[ExtraOscillator::new(1.0, 0.4, 5.0)],
        attack: 0.002,
        decay: 0.7,
        sustain: 0.0,
        release: 0.1,
        lowpass_multiplier: 6.0,
        filter_env_amount: 4.0,
        filter_env_time: 0.08,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.7, 0.5, 0.35, 0.2, 0.12]),
        attack: 0.003,
        decay: 0.55,
        sustain: 0.25,
        release: 0.1,
        lowpass_multiplier: 2.2,
        resonance: Some(2.0),
        filter_env_amount: 2.0,
        filter_env_time: 0.06,
        noise_level: 0.12,
        noise_decay: 0.02,
        noise_filter_multiplier: 5.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.3, 0.5, 0.2, 0.3, 0.1]),
        attack: 0.002,
        decay: 0.8,
        sustain: 0.1,
        release: 0.1,
        lowpass_multiplier: 5.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.6, 0.4]),
        attack: 0.001,
        decay: 0.12,
        sustain: 0.0,
        release: 0.04,
        lowpass_multiplier: 2.0,
        resonance: Some(1.0),
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        extra_oscillators: &[
            ExtraOscillator::new(1.0, 0.8, 10.0),
            ExtraOscillator::new(2.0, 0.3, 0.0),
        ],
        attack: 0.003,
        decay: 0.5,
        sustain: 0.7,
        release: 0.1,
        lowpass_multiplier: 6.0,
        drive: 3.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Square,
        extra_oscillators: &[ExtraOscillator::new(1.4983, 0.6, 0.0)],
        attack: 0.003,
        decay: 0.5,
        sustain: 0.8,
        release: 0.1,
        lowpass_multiplier: 5.0,
        drive: 6.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sine,
        extra_oscillators: &[
            ExtraOscillator::new(2.0, 1.0, 0.0),
            ExtraOscillator::new(4.0, 0.4, 0.0),
        ],
        attack: 0.002,
        decay: 0.9,
        sustain: 0.0,
        release: 0.2,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Triangle,
        attack: 0.01,
        decay: 0.6,
        sustain: 0.1,
        release: 0.08,
        lowpass_multiplier: 2.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.6, 0.3, 0.1]),
        attack: 0.008,
        decay: 0.7,
        sustain: 0.4,
        release: 0.08,
        lowpass_multiplier: 2.5,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        attack: 0.002,
        decay: 0.5,
        sustain: 0.3,
        release: 0.06,
        lowpass_multiplier: 4.0,
        filter_env_amount: 2.0,
        filter_env_time: 0.05,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.3]),
        attack: 0.03,
        decay: 0.4,
        sustain: 0.7,
        release: 0.1,
        vibrato_rate_hz: 5.0,
        vibrato_depth_cents: 8.0,
        vibrato_delay: 0.3,
        bend_semitones: -0.5,
        bend_time: 0.06,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        attack: 0.001,
        decay: 0.3,
        sustain: 0.2,
        release: 0.05,
        lowpass_multiplier: 6.0,
        filter_env_amount: 6.0,
        filter_env_time: 0.04,
        noise_level: 0.25,
        noise_decay: 0.02,
        noise_filter_multiplier: 6.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Square,
        attack: 0.001,
        decay: 0.25,
        sustain: 0.15,
        release: 0.05,
        lowpass_multiplier: 5.0,
        resonance: Some(4.0),
        filter_env_amount: 5.0,
        filter_env_time: 0.03,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        attack: 0.002,
        decay: 0.3,
        sustain: 0.5,
        release: 0.06,
        lowpass_multiplier: 2.0,
        resonance: Some(6.0),
        filter_env_amount: 6.0,
        filter_env_time: 0.12,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Square,
        extra_oscillators: &[ExtraOscillator::new(1.0, 0.8, 12.0)],
        attack: 0.003,
        decay: 0.4,
        sustain: 0.6,
        release: 0.08,
        lowpass_multiplier: 3.0,
        resonance: Some(3.0),
        filter_env_amount: 3.0,
        filter_env_time: 0.2,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        attack: 0.05,
        decay: 0.3,
        sustain: 0.9,
        release: 0.15,
        lowpass_multiplier: 6.0,
        vibrato_rate_hz: 6.0,
        vibrato_depth_cents: 20.0,
        vibrato_delay: 0.2,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        attack: 0.09,
        decay: 0.3,
        sustain: 0.9,
        release: 0.18,
        lowpass_multiplier: 3.5,
        vibrato_rate_hz: 5.0,
        vibrato_depth_cents: 12.0,
        vibrato_delay: 0.3,
        noise_level: 0.04,
        noise_decay: 0.3,
        noise_filter_multiplier: 4.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.8, 0.7, 0.5, 0.4, 0.3, 0.2]),
        attack: 0.12,
        decay: 0.3,
        sustain: 0.9,
        release: 0.2,
        lowpass_multiplier: 2.2,
        resonance: Some(1.5),
        vibrato_rate_hz: 4.6,
        vibrato_depth_cents: 14.0,
        vibrato_delay: 0.35,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        extra_oscillators: &[ExtraOscillator::new(0.5, 0.3, 0.0)],
        attack: 0.15,
        decay: 0.3,
        sustain: 0.9,
        release: 0.2,
        lowpass_multiplier: 1.5,
        vibrato_rate_hz: 4.2,
        vibrato_depth_cents: 7.0,
        vibrato_delay: 0.3,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        attack: 0.05,
        decay: 0.3,
        sustain: 0.9,
        release: 0.15,
        lowpass_multiplier: 4.0,
        tremolo_rate_hz: 12.0,
        tremolo_depth: 0.7,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.6, 0.3, 0.2]),
        attack: 0.001,
        decay: 0.25,
        sustain: 0.0,
        release: 0.05,
        lowpass_multiplier: 3.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.4, 0.2, 0.1]),
        extra_oscillators: &[ExtraOscillator::new(2.0, 0.2, 0.0)],
        attack: 0.002,
        decay: 1.3,
        sustain: 0.0,
        release: 0.3,
        lowpass_multiplier: 8.0,
        filter_env_amount: 3.0,
        filter_env_time: 0.05,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sine,
        extra_oscillators: &[
            ExtraOscillator::new(1.5, 0.5, 0.0),
            ExtraOscillator::new(2.0, 0.3, 0.0),
        ],
        attack: 0.002,
        decay: 0.9,
        sustain: 0.0,
        release: 0.3,
        bend_semitones: 0.4,
        bend_time: 0.08,
        noise_level: 0.3,
        noise_decay: 0.06,
        noise_filter_multiplier: 2.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        extra_oscillators: &[
            ExtraOscillator::new(1.0, 1.0, 9.0),
            ExtraOscillator::new(1.0, 1.0, -9.0),
        ],
        attack: 0.25,
        decay: 0.3,
        sustain: 0.9,
        release: 0.4,
        lowpass_multiplier: 4.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        extra_oscillators: &[
            ExtraOscillator::new(1.0, 1.0, 5.0),
            ExtraOscillator::new(1.0, 1.0, -5.0),
        ],
        attack: 0.05,
        decay: 0.3,
        sustain: 0.9,
        release: 0.4,
        lowpass_multiplier: 3.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        extra_oscillators: &[ExtraOscillator::new(1.0, 1.0, 14.0)],
        attack: 0.15,
        decay: 0.3,
        sustain: 0.9,
        release: 0.3,
        lowpass_multiplier: 5.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Square,
        extra_oscillators: &[ExtraOscillator::new(1.0, 1.0, 12.0)],
        attack: 0.04,
        decay: 0.3,
        sustain: 0.9,
        release: 0.35,
        lowpass_multiplier: 3.0,
        tremolo_rate_hz: 3.0,
        tremolo_depth: 0.15,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.8, 0.9, 0.6, 0.4, 0.5, 0.3, 0.2]),
        extra_oscillators: &[ExtraOscillator::new(1.0, 1.0, 8.0)],
        attack: 0.2,
        decay: 0.3,
        sustain: 0.9,
        release: 0.3,
        lowpass_multiplier: 3.0,
        vibrato_rate_hz: 5.0,
        vibrato_depth_cents: 10.0,
        vibrato_delay: 0.3,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.3, 0.1, 0.05]),
        extra_oscillators: &[ExtraOscillator::new(1.0, 1.0, 6.0)],
        attack: 0.2,
        decay: 0.3,
        sustain: 0.9,
        release: 0.3,
        vibrato_rate_hz: 5.0,
        vibrato_depth_cents: 8.0,
        vibrato_delay: 0.3,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Square,
        extra_oscillators: &[ExtraOscillator::new(1.0, 0.7, 9.0)],
        attack: 0.06,
        decay: 0.3,
        sustain: 0.9,
        release: 0.2,
        lowpass_multiplier: 3.0,
        resonance: Some(10.0),
        vibrato_rate_hz: 5.5,
        vibrato_depth_cents: 14.0,
        vibrato_delay: 0.15,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        extra_oscillators: &[
            ExtraOscillator::new(1.5, 0.7, 0.0),
            ExtraOscillator::new(2.0, 0.8, 0.0),
            ExtraOscillator::new(0.5, 0.6, 0.0),
        ],
        attack: 0.002,
        decay: 0.25,
        sustain: 0.0,
        release: 0.1,
        lowpass_multiplier: 8.0,
        noise_level: 0.4,
        noise_decay: 0.08,
        noise_filter_multiplier: 4.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        attack: 0.03,
        decay: 0.3,
        sustain: 0.85,
        release: 0.08,
        lowpass_multiplier: 4.0,
        filter_env_amount: 3.0,
        filter_env_time: 0.06,
        vibrato_rate_hz: 5.5,
        vibrato_depth_cents: 10.0,
        vibrato_delay: 0.3,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        attack: 0.05,
        decay: 0.3,
        sustain: 0.85,
        release: 0.1,
        lowpass_multiplier: 2.5,
        filter_env_amount: 2.0,
        filter_env_time: 0.1,
        bend_semitones: -1.0,
        bend_time: 0.05,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        attack: 0.06,
        decay: 0.3,
        sustain: 0.9,
        release: 0.1,
        lowpass_multiplier: 1.5,
        filter_env_amount: 1.5,
        filter_env_time: 0.1,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        attack: 0.02,
        decay: 0.3,
        sustain: 0.85,
        release: 0.08,
        lowpass_multiplier: 3.0,
        is_bandpass: true,
        resonance: Some(4.0),
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.5, 0.3, 0.15]),
        attack: 0.08,
        decay: 0.3,
        sustain: 0.9,
        release: 0.15,
        lowpass_multiplier: 2.0,
        vibrato_rate_hz: 4.5,
        vibrato_depth_cents: 6.0,
        vibrato_delay: 0.4,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        extra_oscillators: &[
            ExtraOscillator::new(1.0, 1.0, 10.0),
            ExtraOscillator::new(0.5, 0.5, 0.0),
        ],
        attack: 0.05,
        decay: 0.3,
        sustain: 0.85,
        release: 0.1,
        lowpass_multiplier: 3.5,
        filter_env_amount: 2.5,
        filter_env_time: 0.08,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        extra_oscillators: &[ExtraOscillator::new(1.0, 1.0, 15.0)],
        attack: 0.01,
        decay: 0.3,
        sustain: 0.8,
        release: 0.1,
        lowpass_multiplier: 2.0,
        resonance: Some(3.0),
        filter_env_amount: 5.0,
        filter_env_time: 0.25,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        extra_oscillators: &[
            ExtraOscillator::new(1.0, 1.0, -12.0),
            ExtraOscillator::new(0.5, 0.35, 0.0),
        ],
        attack: 0.03,
        decay: 0.4,
        sustain: 0.8,
        release: 0.15,
        lowpass_multiplier: 2.2,
        resonance: Some(1.8),
        filter_env_amount: -0.75,
        filter_env_time: 0.12,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.9, 0.8, 0.6, 0.5, 0.4, 0.3]),
        attack: 0.03,
        decay: 0.3,
        sustain: 0.9,
        release: 0.08,
        lowpass_multiplier: 6.0,
        vibrato_rate_hz: 5.8,
        vibrato_depth_cents: 16.0,
        vibrato_delay: 0.15,
        noise_level: 0.03,
        noise_decay: 0.3,
        noise_filter_multiplier: 4.0,
        drive: 1.3,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.8, 0.7, 0.5, 0.35, 0.25]),
        attack: 0.03,
        decay: 0.3,
        sustain: 0.9,
        release: 0.1,
        lowpass_multiplier: 5.0,
        vibrato_rate_hz: 5.5,
        vibrato_depth_cents: 16.0,
        vibrato_delay: 0.25,
        noise_level: 0.03,
        noise_decay: 0.3,
        noise_filter_multiplier: 3.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.9, 0.6, 0.5, 0.4, 0.3, 0.25]),
        attack: 0.035,
        decay: 0.3,
        sustain: 0.9,
        release: 0.1,
        lowpass_multiplier: 4.0,
        vibrato_rate_hz: 5.2,
        vibrato_depth_cents: 14.0,
        vibrato_delay: 0.25,
        noise_level: 0.05,
        noise_decay: 0.3,
        noise_filter_multiplier: 3.0,
        drive: 1.2,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.9, 0.7, 0.5, 0.4]),
        attack: 0.04,
        decay: 0.3,
        sustain: 0.9,
        release: 0.1,
        lowpass_multiplier: 2.0,
        vibrato_rate_hz: 4.5,
        vibrato_depth_cents: 10.0,
        vibrato_delay: 0.3,
        noise_level: 0.06,
        noise_decay: 0.3,
        noise_filter_multiplier: 2.0,
        drive: 1.8,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[0.2, 1.0, 1.0, 0.7, 0.5, 0.3, 0.2]),
        attack: 0.03,
        decay: 0.3,
        sustain: 0.9,
        release: 0.08,
        lowpass_multiplier: 7.0,
        resonance: Some(3.0),
        vibrato_rate_hz: 5.5,
        vibrato_depth_cents: 10.0,
        vibrato_delay: 0.2,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[0.8, 1.0, 0.5, 0.25, 0.1]),
        attack: 0.04,
        decay: 0.3,
        sustain: 0.9,
        release: 0.1,
        vibrato_rate_hz: 5.0,
        vibrato_depth_cents: 9.0,
        vibrato_delay: 0.25,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[0.3, 1.0, 1.0, 0.9, 0.7, 0.5, 0.4]),
        attack: 0.04,
        decay: 0.3,
        sustain: 0.9,
        release: 0.1,
        lowpass_multiplier: 2.0,
        resonance: Some(2.0),
        noise_level: 0.04,
        noise_decay: 0.3,
        noise_filter_multiplier: 2.0,
        drive: 1.5,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.0, 0.5, 0.0, 0.3, 0.0, 0.15, 0.0, 0.1]),
        attack: 0.03,
        decay: 0.3,
        sustain: 0.9,
        release: 0.08,
        lowpass_multiplier: 5.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.15]),
        attack: 0.02,
        decay: 0.3,
        sustain: 0.9,
        release: 0.06,
        vibrato_rate_hz: 6.0,
        vibrato_depth_cents: 12.0,
        vibrato_delay: 0.2,
        noise_level: 0.08,
        noise_decay: 0.5,
        noise_filter_multiplier: 4.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.25, 0.1]),
        attack: 0.05,
        decay: 0.3,
        sustain: 0.9,
        release: 0.1,
        vibrato_rate_hz: 5.0,
        vibrato_depth_cents: 10.0,
        vibrato_delay: 0.3,
        noise_level: 0.1,
        noise_decay: 0.5,
        noise_filter_multiplier: 3.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.3, 0.2, 0.05]),
        attack: 0.02,
        decay: 0.3,
        sustain: 0.9,
        release: 0.06,
        noise_level: 0.05,
        noise_decay: 0.04,
        noise_filter_multiplier: 5.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sine,
        attack: 0.06,
        decay: 0.3,
        sustain: 0.9,
        release: 0.12,
        noise_level: 0.2,
        noise_decay: 0.5,
        noise_filter_multiplier: 2.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sine,
        attack: 0.08,
        decay: 0.3,
        sustain: 0.8,
        release: 0.15,
        lowpass_multiplier: 1.5,
        noise_level: 0.3,
        noise_decay: 0.6,
        noise_filter_multiplier: 1.2,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.3]),
        attack: 0.1,
        decay: 0.3,
        sustain: 0.9,
        release: 0.15,
        vibrato_rate_hz: 4.0,
        vibrato_depth_cents: 20.0,
        vibrato_delay: 0.2,
        bend_semitones: -0.8,
        bend_time: 0.15,
        noise_level: 0.25,
        noise_decay: 0.4,
        noise_filter_multiplier: 2.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sine,
        attack: 0.01,
        decay: 0.3,
        sustain: 0.95,
        release: 0.05,
        vibrato_rate_hz: 6.0,
        vibrato_depth_cents: 25.0,
        vibrato_delay: 0.1,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.1, 0.05]),
        attack: 0.03,
        decay: 0.3,
        sustain: 0.9,
        release: 0.08,
        vibrato_rate_hz: 5.0,
        vibrato_depth_cents: 6.0,
        vibrato_delay: 0.3,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Square,
        attack: 0.003,
        decay: 0.3,
        sustain: 1.0,
        release: 0.02,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        attack: 0.003,
        decay: 0.3,
        sustain: 1.0,
        release: 0.03,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.5, 0.2]),
        attack: 0.01,
        decay: 0.3,
        sustain: 0.95,
        release: 0.05,
        vibrato_rate_hz: 5.5,
        vibrato_depth_cents: 8.0,
        vibrato_delay: 0.2,
        noise_level: 0.08,
        noise_decay: 0.5,
        noise_filter_multiplier: 3.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Square,
        attack: 0.005,
        decay: 0.3,
        sustain: 0.9,
        release: 0.05,
        lowpass_multiplier: 4.0,
        noise_level: 0.5,
        noise_decay: 0.04,
        noise_filter_multiplier: 4.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        extra_oscillators: &[ExtraOscillator::new(1.0, 0.6, 8.0)],
        attack: 0.003,
        decay: 0.3,
        sustain: 0.9,
        release: 0.05,
        lowpass_multiplier: 6.0,
        drive: 3.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        attack: 0.02,
        decay: 0.3,
        sustain: 0.9,
        release: 0.08,
        lowpass_multiplier: 2.0,
        resonance: Some(10.0),
        vibrato_rate_hz: 5.0,
        vibrato_depth_cents: 12.0,
        vibrato_delay: 0.2,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        extra_oscillators: &[ExtraOscillator::new(1.4983, 0.8, 0.0)],
        attack: 0.003,
        decay: 0.3,
        sustain: 1.0,
        release: 0.03,
        lowpass_multiplier: 5.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        extra_oscillators: &[ExtraOscillator::new(0.5, 0.8, 0.0)],
        attack: 0.003,
        decay: 0.3,
        sustain: 1.0,
        release: 0.03,
        lowpass_multiplier: 5.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sine,
        extra_oscillators: &[
            ExtraOscillator::new(2.0, 0.4, 0.0),
            ExtraOscillator::new(3.0, 0.2, 0.0),
        ],
        attack: 0.015,
        decay: 0.5,
        sustain: 0.8,
        release: 0.6,
        fm_ratio: 2.0,
        fm_index: 1.2,
        fm_decay: 0.8,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        extra_oscillators: &[ExtraOscillator::new(1.0, 1.0, 8.0)],
        attack: 0.05,
        decay: 0.5,
        sustain: 0.9,
        release: 0.6,
        lowpass_multiplier: 1.5,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        extra_oscillators: &[
            ExtraOscillator::new(1.0, 1.0, 12.0),
            ExtraOscillator::new(1.0, 1.0, -12.0),
        ],
        attack: 0.1,
        decay: 0.5,
        sustain: 0.8,
        release: 0.5,
        lowpass_multiplier: 3.0,
        filter_env_amount: 2.0,
        filter_env_time: 0.5,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.8, 0.9, 0.6, 0.4, 0.5, 0.3]),
        extra_oscillators: &[ExtraOscillator::new(1.0, 1.0, 7.0)],
        attack: 0.06,
        decay: 0.5,
        sustain: 0.9,
        release: 0.7,
        vibrato_rate_hz: 4.0,
        vibrato_depth_cents: 8.0,
        vibrato_delay: 0.5,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        attack: 0.06,
        decay: 0.5,
        sustain: 0.9,
        release: 0.5,
        lowpass_multiplier: 2.0,
        filter_env_amount: 1.5,
        filter_env_time: 0.8,
        vibrato_rate_hz: 3.0,
        vibrato_depth_cents: 6.0,
        vibrato_delay: 0.5,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sine,
        extra_oscillators: &[
            ExtraOscillator::new(2.01, 0.6, 0.0),
            ExtraOscillator::new(3.47, 0.4, 0.0),
            ExtraOscillator::new(5.3, 0.3, 0.0),
        ],
        attack: 0.025,
        decay: 0.5,
        sustain: 0.9,
        release: 0.7,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sine,
        extra_oscillators: &[
            ExtraOscillator::new(2.0, 0.5, 0.0),
            ExtraOscillator::new(4.0, 0.25, 0.0),
        ],
        attack: 0.05,
        decay: 0.5,
        sustain: 0.9,
        release: 0.8,
        tremolo_rate_hz: 3.0,
        tremolo_depth: 0.3,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        attack: 0.03,
        decay: 0.5,
        sustain: 0.9,
        release: 0.6,
        lowpass_multiplier: 1.0,
        resonance: Some(3.5),
        filter_env_amount: 6.0,
        filter_env_time: 1.2,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sine,
        attack: 0.005,
        decay: 0.4,
        sustain: 0.3,
        release: 0.3,
        noise_level: 0.3,
        noise_decay: 0.3,
        noise_filter_multiplier: 3.0,
        fm_ratio: 7.1,
        fm_index: 3.0,
        fm_decay: 0.05,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        extra_oscillators: &[
            ExtraOscillator::new(1.0, 1.0, 10.0),
            ExtraOscillator::new(0.5, 0.6, -6.0),
        ],
        attack: 0.06,
        decay: 0.5,
        sustain: 0.9,
        release: 0.9,
        lowpass_multiplier: 2.0,
        vibrato_rate_hz: 2.0,
        vibrato_depth_cents: 8.0,
        vibrato_delay: 0.4,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sine,
        extra_oscillators: &[ExtraOscillator::new(3.0, 0.3, 0.0)],
        attack: 0.002,
        decay: 1.0,
        sustain: 0.1,
        release: 0.4,
        fm_ratio: 7.0,
        fm_index: 2.0,
        fm_decay: 0.4,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Triangle,
        extra_oscillators: &[ExtraOscillator::new(2.0, 0.5, 0.0)],
        attack: 0.035,
        decay: 0.5,
        sustain: 0.9,
        release: 0.6,
        lowpass_multiplier: 3.0,
        tremolo_rate_hz: 2.0,
        tremolo_depth: 0.4,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        extra_oscillators: &[
            ExtraOscillator::new(2.0, 0.5, 0.0),
            ExtraOscillator::new(4.0, 0.25, 0.0),
        ],
        attack: 0.2,
        decay: 0.5,
        sustain: 0.9,
        release: 0.6,
        lowpass_multiplier: 10.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        attack: 0.2,
        decay: 0.5,
        sustain: 0.9,
        release: 0.5,
        lowpass_multiplier: 2.0,
        resonance: Some(12.0),
        vibrato_rate_hz: 3.0,
        vibrato_depth_cents: 60.0,
        vibrato_delay: 0.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Square,
        attack: 0.005,
        decay: 0.4,
        sustain: 0.5,
        release: 0.2,
        lowpass_multiplier: 3.0,
        echo_delay: 0.18,
        echo_feedback: 0.45,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sine,
        attack: 0.02,
        decay: 0.5,
        sustain: 0.8,
        release: 0.4,
        bend_semitones: 2.0,
        bend_time: 0.3,
        fm_ratio: 0.5,
        fm_index: 6.0,
        fm_decay: 0.6,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        extra_oscillators: &[ExtraOscillator::new(2.0, 0.3, 3.0)],
        attack: 0.002,
        decay: 1.2,
        sustain: 0.1,
        release: 0.3,
        lowpass_multiplier: 8.0,
        resonance: Some(5.0),
        filter_env_amount: 4.0,
        filter_env_time: 0.2,
        bend_semitones: 0.3,
        bend_time: 0.1,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[
            1.0, 0.85, 0.9, 0.6, 0.7, 0.5, 0.5, 0.4, 0.35, 0.3, 0.25, 0.2,
        ]),
        attack: 0.008,
        decay: 0.3,
        sustain: 0.0,
        release: 0.05,
        lowpass_multiplier: 9.0,
        resonance: Some(2.5),
        bend_semitones: 0.12,
        bend_time: 0.03,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        attack: 0.001,
        decay: 0.3,
        sustain: 0.0,
        release: 0.05,
        lowpass_multiplier: 6.0,
        resonance: Some(6.0),
        noise_level: 0.25,
        noise_decay: 0.02,
        noise_filter_multiplier: 8.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[1.0, 0.4]),
        attack: 0.002,
        decay: 0.7,
        sustain: 0.0,
        release: 0.2,
        bend_semitones: 0.5,
        bend_time: 0.02,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sine,
        attack: 0.001,
        decay: 0.5,
        sustain: 0.0,
        release: 0.2,
        fm_ratio: 5.4,
        fm_index: 1.5,
        fm_decay: 0.05,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        extra_oscillators: &[
            ExtraOscillator::new(0.5, 0.4, 0.0),
            ExtraOscillator::new(1.0, 0.5, 6.0),
        ],
        attack: 0.02,
        decay: 0.3,
        sustain: 1.0,
        release: 0.1,
        lowpass_multiplier: 6.0,
        resonance: Some(2.0),
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sawtooth,
        attack: 0.03,
        decay: 0.3,
        sustain: 0.9,
        release: 0.08,
        lowpass_multiplier: 7.0,
        vibrato_rate_hz: 6.5,
        vibrato_depth_cents: 25.0,
        vibrato_delay: 0.05,
        bend_semitones: -0.3,
        bend_time: 0.04,
        noise_level: 0.05,
        noise_decay: 0.2,
        noise_filter_multiplier: 5.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Harmonics(&[0.3, 1.0, 1.0, 0.8, 0.6, 0.5]),
        attack: 0.03,
        decay: 0.3,
        sustain: 0.9,
        release: 0.08,
        lowpass_multiplier: 6.0,
        vibrato_rate_hz: 6.0,
        vibrato_depth_cents: 20.0,
        vibrato_delay: 0.1,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sine,
        attack: 0.001,
        decay: 0.8,
        sustain: 0.0,
        release: 0.3,
        fm_ratio: 8.0,
        fm_index: 2.0,
        fm_decay: 0.3,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Triangle,
        extra_oscillators: &[ExtraOscillator::new(2.3, 0.5, 0.0)],
        attack: 0.001,
        decay: 0.2,
        sustain: 0.0,
        release: 0.08,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sine,
        extra_oscillators: &[
            ExtraOscillator::new(2.0, 0.5, 0.0),
            ExtraOscillator::new(3.9, 0.3, 0.0),
        ],
        attack: 0.002,
        decay: 0.5,
        sustain: 0.0,
        release: 0.2,
        bend_semitones: 0.2,
        bend_time: 0.02,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sine,
        extra_oscillators: &[ExtraOscillator::new(2.6, 0.5, 0.0)],
        attack: 0.001,
        decay: 0.06,
        sustain: 0.0,
        release: 0.03,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sine,
        attack: 0.001,
        decay: 0.5,
        sustain: 0.0,
        release: 0.2,
        bend_semitones: 1.0,
        bend_time: 0.05,
        noise_level: 0.5,
        noise_decay: 0.05,
        noise_filter_multiplier: 2.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sine,
        extra_oscillators: &[ExtraOscillator::new(1.6, 0.3, 0.0)],
        attack: 0.001,
        decay: 0.35,
        sustain: 0.0,
        release: 0.15,
        bend_semitones: 0.5,
        bend_time: 0.1,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Triangle,
        attack: 0.001,
        decay: 0.3,
        sustain: 0.0,
        release: 0.1,
        bend_semitones: 1.0,
        bend_time: 0.2,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        attack: 0.01,
        decay: 0.3,
        sustain: 1.0,
        release: 0.05,
        lowpass_multiplier: 12.0,
        is_reverse: true,
        is_pitched_noise: true,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        attack: 0.002,
        decay: 0.1,
        sustain: 0.0,
        release: 0.05,
        lowpass_multiplier: 2.0,
        is_bandpass: true,
        resonance: Some(2.0),
        bend_semitones: 1.0,
        bend_time: 0.08,
        is_pitched_noise: true,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        attack: 0.05,
        decay: 0.3,
        sustain: 0.8,
        release: 0.15,
        lowpass_multiplier: 1.0,
        is_bandpass: true,
        resonance: Some(1.0),
        is_pitched_noise: true,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        attack: 0.06,
        decay: 0.5,
        sustain: 0.9,
        release: 0.6,
        lowpass_multiplier: 4.0,
        tremolo_rate_hz: 0.3,
        tremolo_depth: 0.6,
        is_pitched_noise: true,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Sine,
        attack: 0.005,
        decay: 0.3,
        sustain: 0.9,
        release: 0.05,
        vibrato_rate_hz: 12.0,
        vibrato_depth_cents: 200.0,
        vibrato_delay: 0.0,
        bend_semitones: 5.0,
        bend_time: 0.05,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        waveform: Waveform::Square,
        extra_oscillators: &[ExtraOscillator::new(1.25, 0.6, 0.0)],
        attack: 0.005,
        decay: 0.3,
        sustain: 0.9,
        release: 0.05,
        lowpass_multiplier: 4.0,
        tremolo_rate_hz: 20.0,
        tremolo_depth: 1.0,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        attack: 0.1,
        decay: 0.3,
        sustain: 0.9,
        release: 0.2,
        lowpass_multiplier: 1.0,
        tremolo_rate_hz: 12.0,
        tremolo_depth: 1.0,
        is_pitched_noise: true,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        attack: 0.05,
        decay: 0.3,
        sustain: 0.9,
        release: 0.3,
        lowpass_multiplier: 3.0,
        is_bandpass: true,
        resonance: Some(0.7),
        tremolo_rate_hz: 17.0,
        tremolo_depth: 0.8,
        is_pitched_noise: true,
        ..DEFAULT_RECIPE
    },
    InstrumentRecipe {
        attack: 0.001,
        decay: 0.3,
        sustain: 0.0,
        release: 0.1,
        lowpass_multiplier: 6.0,
        is_pitched_noise: true,
        ..DEFAULT_RECIPE
    },
];
