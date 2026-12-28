use std::f64::consts::TAU;
use std::sync::OnceLock;

use super::drum::ActiveDrum;
use super::dsp::NoiseTable;
use super::song::{MeshSeqDrumPattern, MeshSeqNote, MeshSeqSong};
use super::tables::{
    DEFAULT_VOICE_INDEX, INSTRUMENT_COUNT, InstrumentRecipe, SynthConstants, Waveform,
    instrument_level, instrument_recipe,
};

#[derive(Debug, Clone, Copy)]
struct FilterSection {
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

impl FilterSection {
    fn new(n2: f64, n1: f64, n0: f64, d2: f64, d1: f64, d0: f64, bilinear_k: f64) -> Self {
        let k_sq = bilinear_k * bilinear_k;
        let num0 = n2 * k_sq + n1 * bilinear_k + n0;
        let num1 = -2.0 * n2 * k_sq + 2.0 * n0;
        let num2 = n2 * k_sq - n1 * bilinear_k + n0;
        let den0 = d2 * k_sq + d1 * bilinear_k + d0;
        let den1 = -2.0 * d2 * k_sq + 2.0 * d0;
        let den2 = d2 * k_sq - d1 * bilinear_k + d0;
        let scale = if den0 == 0.0 { 0.0 } else { 1.0 / den0 };
        Self {
            b0: num0 * scale,
            b1: num1 * scale,
            b2: num2 * scale,
            a1: den1 * scale,
            a2: den2 * scale,
            x1: 0.0,
            x2: 0.0,
            y1: 0.0,
            y2: 0.0,
        }
    }

    fn process(&mut self, sample: f64) -> f64 {
        let output = self.b0 * sample + self.b1 * self.x1 + self.b2 * self.x2
            - self.a1 * self.y1
            - self.a2 * self.y2;
        self.x2 = self.x1;
        self.x1 = sample;
        self.y2 = self.y1;
        self.y1 = output;
        output
    }
}

#[derive(Debug, Clone, Copy)]
pub struct AWeightFilter {
    stage_a: FilterSection,
    stage_b: FilterSection,
    stage_c: FilterSection,
    gain: f64,
}

impl AWeightFilter {
    const POLE_LOW_HZ: f64 = 20.598_997;
    const POLE_MID_LOW_HZ: f64 = 107.652_65;
    const POLE_MID_HIGH_HZ: f64 = 737.862_23;
    const POLE_HIGH_HZ: f64 = 12_194.217;
    const POLE_OFFSET_DB: f64 = 2.0;

    const CALIBRATION_FREQUENCY_HZ: f64 = 1000.0;
    const CALIBRATION_DURATION_SECONDS: f64 = 0.1;

    pub fn amplitude_gain(frequency_hz: f64) -> f64 {
        if frequency_hz <= 0.0 || !frequency_hz.is_finite() {
            return 0.0;
        }
        let freq_sq = frequency_hz * frequency_hz;
        let high_sq = Self::POLE_HIGH_HZ * Self::POLE_HIGH_HZ;
        let numerator = high_sq * freq_sq * freq_sq;
        let denominator = (freq_sq + Self::POLE_LOW_HZ * Self::POLE_LOW_HZ)
            * ((freq_sq + Self::POLE_MID_LOW_HZ * Self::POLE_MID_LOW_HZ)
                * (freq_sq + Self::POLE_MID_HIGH_HZ * Self::POLE_MID_HIGH_HZ))
                .sqrt()
            * (freq_sq + high_sq);
        if denominator <= 0.0 || numerator <= 0.0 {
            return 0.0;
        }
        let decibels = 20.0 * (numerator / denominator).log10() + Self::POLE_OFFSET_DB;
        10.0_f64.powf(decibels / 20.0)
    }

    pub fn calibrated(sample_rate: f64) -> Self {
        let mut probe = Self::with_gain(sample_rate, 1.0);
        let count = ((Self::CALIBRATION_DURATION_SECONDS * sample_rate).round() as usize).max(2);
        let angular_step = TAU * Self::CALIBRATION_FREQUENCY_HZ / sample_rate;
        let mut sum_squares = 0.0;
        let measure_start = count / 2;
        for index in 0..count {
            let output = probe.process((angular_step * (index as f64)).sin());
            if index >= measure_start {
                sum_squares += output * output;
            }
        }
        let measured_count = count - measure_start;
        let measured_rms = if measured_count > 0 {
            (sum_squares / (measured_count as f64)).sqrt()
        } else {
            0.0
        };
        let target_rms = Self::amplitude_gain(Self::CALIBRATION_FREQUENCY_HZ) / 2.0_f64.sqrt();
        let gain = if measured_rms > 0.0 {
            target_rms / measured_rms
        } else {
            0.0
        };
        Self::with_gain(sample_rate, gain)
    }

    pub fn process(&mut self, sample: f64) -> f64 {
        let first = self.stage_a.process(sample);
        let second = self.stage_b.process(first);
        self.gain * self.stage_c.process(second)
    }

    fn with_gain(sample_rate: f64, gain: f64) -> Self {
        let bilinear_k = 2.0 * sample_rate;
        let pole_low = TAU * Self::POLE_LOW_HZ;
        let pole_mid_low = TAU * Self::POLE_MID_LOW_HZ;
        let pole_mid_high = TAU * Self::POLE_MID_HIGH_HZ;
        let pole_high = TAU * Self::POLE_HIGH_HZ;
        Self {
            stage_a: FilterSection::new(
                1.0,
                0.0,
                0.0,
                1.0,
                2.0 * pole_low,
                pole_low * pole_low,
                bilinear_k,
            ),
            stage_b: FilterSection::new(
                1.0,
                0.0,
                0.0,
                1.0,
                pole_mid_low + pole_high,
                pole_mid_low * pole_high,
                bilinear_k,
            ),
            stage_c: FilterSection::new(
                0.0,
                0.0,
                1.0,
                1.0,
                pole_mid_high + pole_high,
                pole_mid_high * pole_high,
                bilinear_k,
            ),
            gain,
        }
    }
}

pub struct WaveformLoudness;

impl WaveformLoudness {
    const CONCERT_A_HZ: f64 = 440.0;
    const MIDI_A4: i32 = 69;
    const SEMITONES_PER_OCTAVE: f64 = 12.0;
    const MINIMUM_REFERENCE_WEIGHT: f64 = 0.000_001;
    const NYQUIST_FRACTION: f64 = 0.45;
    const MAXIMUM_HARMONIC: usize = 8192;
    const DRUM_MEASURE_WINDOW_SECONDS: f64 = 0.05;

    pub fn amplitude_weight(instrument: usize, pitch: u8, attack: bool) -> f64 {
        let index = if instrument < INSTRUMENT_COUNT {
            instrument
        } else {
            DEFAULT_VOICE_INDEX
        };
        let raw = Self::spectral_ratio(instrument_recipe(index), pitch, attack);
        let reference = Self::reference_weights()[index];
        if reference > Self::MINIMUM_REFERENCE_WEIGHT {
            raw / reference
        } else {
            raw
        }
    }

    pub fn drum_amplitude(sound: usize) -> f64 {
        let amplitudes = Self::measured_amplitudes();
        amplitudes
            .get(sound)
            .copied()
            .unwrap_or(amplitudes[MeshSeqDrumPattern::SOUND_COUNT - 1])
    }

    fn reference_weights() -> &'static [f64; INSTRUMENT_COUNT] {
        static WEIGHTS: OnceLock<[f64; INSTRUMENT_COUNT]> = OnceLock::new();
        WEIGHTS.get_or_init(|| {
            let mut weights = [0.0_f64; INSTRUMENT_COUNT];
            for (index, slot) in weights.iter_mut().enumerate() {
                *slot = Self::spectral_ratio(instrument_recipe(index), Self::MIDI_A4 as u8, false);
            }
            weights
        })
    }

    fn measured_amplitudes() -> &'static [f64; MeshSeqDrumPattern::SOUND_COUNT] {
        static DRUMS: OnceLock<[f64; MeshSeqDrumPattern::SOUND_COUNT]> = OnceLock::new();
        DRUMS.get_or_init(Self::measure_drum_amplitudes)
    }

    fn spectral_ratio(recipe: &InstrumentRecipe, pitch: u8, attack: bool) -> f64 {
        let fundamental_hz = Self::CONCERT_A_HZ
            * 2.0_f64
                .powf(f64::from(i32::from(pitch) - Self::MIDI_A4) / Self::SEMITONES_PER_OCTAVE);
        if fundamental_hz <= 0.0 || !fundamental_hz.is_finite() {
            return 0.0;
        }
        if recipe.is_pitched_noise {
            let center_hz =
                Self::cutoff_hz(fundamental_hz, recipe, attack).unwrap_or(fundamental_hz);
            return AWeightFilter::amplitude_gain(center_hz);
        }

        let cutoff = Self::cutoff_hz(fundamental_hz, recipe, attack);
        let total_level = 1.0
            + recipe
                .extra_oscillators
                .iter()
                .map(|extra| f64::from(extra.level))
                .sum::<f64>();
        if total_level <= 0.0 {
            return 0.0;
        }

        let mut weighted = 0.0;
        let mut unweighted = 0.0;
        Self::add_waveform(
            recipe.waveform,
            fundamental_hz,
            1.0 / total_level,
            cutoff,
            recipe.is_bandpass,
            &mut weighted,
            &mut unweighted,
        );
        for extra in recipe.extra_oscillators {
            if extra.level <= 0.0 {
                continue;
            }
            Self::add_waveform(
                recipe.waveform,
                fundamental_hz * f64::from(extra.ratio),
                f64::from(extra.level) / total_level,
                cutoff,
                recipe.is_bandpass,
                &mut weighted,
                &mut unweighted,
            );
        }
        if unweighted <= 0.0 {
            return 0.0;
        }
        (weighted / unweighted).sqrt()
    }

    fn cutoff_hz(fundamental_hz: f64, recipe: &InstrumentRecipe, attack: bool) -> Option<f64> {
        if recipe.lowpass_multiplier <= 0.0 {
            return None;
        }
        let offset = if recipe.is_bandpass {
            0.0
        } else {
            SynthConstants::LOWPASS_OFFSET_HZ
        };
        let cut = (fundamental_hz * f64::from(recipe.lowpass_multiplier) + offset)
            .min(SynthConstants::LOWPASS_CEILING_HZ);
        if !attack || recipe.filter_env_amount == 0.0 {
            return Some(cut);
        }
        let opened = cut * (1.0 + f64::from(recipe.filter_env_amount));
        Some(opened.clamp(
            SynthConstants::MINIMUM_CUTOFF_HZ,
            SynthConstants::OPENED_LOWPASS_CEILING_HZ,
        ))
    }

    fn add_waveform(
        waveform: Waveform,
        fundamental_hz: f64,
        level: f64,
        cutoff_hz: Option<f64>,
        bandpass: bool,
        weighted_power: &mut f64,
        unweighted_power: &mut f64,
    ) {
        if level <= 0.0 || fundamental_hz <= 0.0 || !fundamental_hz.is_finite() {
            return;
        }
        let nyquist_hz = SynthConstants::DEFAULT_SAMPLE_RATE * Self::NYQUIST_FRACTION;
        match waveform {
            Waveform::Sine => Self::add_partial(
                fundamental_hz,
                level,
                cutoff_hz,
                bandpass,
                nyquist_hz,
                weighted_power,
                unweighted_power,
            ),
            Waveform::Sawtooth => Self::add_harmonic_series(
                fundamental_hz,
                level,
                false,
                false,
                cutoff_hz,
                bandpass,
                nyquist_hz,
                weighted_power,
                unweighted_power,
            ),
            Waveform::Square => Self::add_harmonic_series(
                fundamental_hz,
                level,
                true,
                false,
                cutoff_hz,
                bandpass,
                nyquist_hz,
                weighted_power,
                unweighted_power,
            ),
            Waveform::Triangle => Self::add_harmonic_series(
                fundamental_hz,
                level,
                true,
                true,
                cutoff_hz,
                bandpass,
                nyquist_hz,
                weighted_power,
                unweighted_power,
            ),
            Waveform::Harmonics(amplitudes) => {
                for (offset, &amplitude) in amplitudes.iter().enumerate() {
                    if amplitude <= 0.0 {
                        continue;
                    }
                    let harmonic = offset + 1;
                    if harmonic > Self::MAXIMUM_HARMONIC {
                        break;
                    }
                    Self::add_partial(
                        fundamental_hz * (harmonic as f64),
                        level * f64::from(amplitude),
                        cutoff_hz,
                        bandpass,
                        nyquist_hz,
                        weighted_power,
                        unweighted_power,
                    );
                }
            }
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn add_harmonic_series(
        fundamental_hz: f64,
        level: f64,
        odd_only: bool,
        inverse_square: bool,
        cutoff_hz: Option<f64>,
        bandpass: bool,
        nyquist_hz: f64,
        weighted_power: &mut f64,
        unweighted_power: &mut f64,
    ) {
        let step = if odd_only { 2 } else { 1 };
        let mut harmonic = 1usize;
        while harmonic <= Self::MAXIMUM_HARMONIC {
            let frequency_hz = fundamental_hz * (harmonic as f64);
            if frequency_hz >= nyquist_hz {
                break;
            }
            let harmonic_scale = if inverse_square {
                (harmonic * harmonic) as f64
            } else {
                harmonic as f64
            };
            Self::add_partial(
                frequency_hz,
                level / harmonic_scale,
                cutoff_hz,
                bandpass,
                nyquist_hz,
                weighted_power,
                unweighted_power,
            );
            harmonic += step;
        }
    }

    fn add_partial(
        frequency_hz: f64,
        amplitude: f64,
        cutoff_hz: Option<f64>,
        bandpass: bool,
        nyquist_hz: f64,
        weighted_power: &mut f64,
        unweighted_power: &mut f64,
    ) {
        if amplitude <= 0.0 || frequency_hz <= 0.0 || frequency_hz >= nyquist_hz {
            return;
        }
        let power = amplitude * amplitude;
        let filter = cutoff_hz.map_or(1.0, |c| Self::filter_power_gain(frequency_hz, c, bandpass));
        let a_amp = AWeightFilter::amplitude_gain(frequency_hz);
        *unweighted_power += power;
        *weighted_power += power * a_amp * a_amp * filter;
    }

    fn filter_power_gain(frequency_hz: f64, cutoff_hz: f64, bandpass: bool) -> f64 {
        if cutoff_hz <= 0.0 || frequency_hz <= 0.0 {
            return 1.0;
        }
        let ratio = frequency_hz / cutoff_hz;
        if bandpass {
            let detune = ratio - (1.0 / ratio);
            return 1.0 / (1.0 + detune * detune);
        }
        let squared = ratio * ratio;
        1.0 / (1.0 + squared * squared)
    }

    fn measure_drum_amplitudes() -> [f64; MeshSeqDrumPattern::SOUND_COUNT] {
        let sample_rate = SynthConstants::DEFAULT_SAMPLE_RATE;
        let prototype = AWeightFilter::calibrated(sample_rate);
        let noise = NoiseTable::deterministic_default();
        let mut results = [0.0_f64; MeshSeqDrumPattern::SOUND_COUNT];
        for (sound, slot) in results.iter_mut().enumerate() {
            *slot = Self::measured_drum_amplitude(sound as u8, noise, sample_rate, prototype);
        }
        results
    }

    fn measured_drum_amplitude(
        sound: u8,
        noise: &[f32],
        sample_rate: f64,
        mut filter: AWeightFilter,
    ) -> f64 {
        let mut drum = ActiveDrum::new(sound, 1.0, sample_rate, 0);
        let window_count =
            ((Self::DRUM_MEASURE_WINDOW_SECONDS * sample_rate).round() as usize).max(1);
        let mut ring = vec![0.0_f64; window_count];
        let mut cursor = 0usize;
        let mut filled = 0usize;
        let mut sum_squares = 0.0_f64;
        let mut max_mean_square = 0.0_f64;
        while !drum.is_finished() {
            let weighted = filter.process(f64::from(drum.next_sample(noise)));
            let squared = weighted * weighted;
            if filled == window_count {
                sum_squares -= ring[cursor];
            } else {
                filled += 1;
            }
            ring[cursor] = squared;
            sum_squares += squared;
            if sum_squares < 0.0 {
                sum_squares = 0.0;
            }
            cursor += 1;
            if cursor == window_count {
                cursor = 0;
            }
            if filled == window_count {
                max_mean_square = max_mean_square.max(sum_squares / (window_count as f64));
            }
        }
        if filled > 0 && filled < window_count {
            max_mean_square = max_mean_square.max(sum_squares / (filled as f64));
        }
        max_mean_square.sqrt()
    }
}

const MAX_VISUAL_SUSTAIN: f64 = 0.35;
const MINIMUM_DECAY_SECONDS: f64 = 0.08;
const DECAY_TIME_SCALE: f64 = 0.45;
const SUSTAIN_SCALE: f64 = 0.55;
const BUCKET_END_EPSILON: f64 = 0.0001;

pub fn build_waveform_bars(song: &MeshSeqSong, bar_count: usize) -> Vec<f32> {
    if bar_count == 0 {
        return Vec::new();
    }
    let total_steps = song.total_steps();
    let total_swung = song.swung_step(total_steps);
    let step_seconds = song.step_duration_seconds();
    if total_steps == 0
        || total_swung <= 0.0
        || !total_swung.is_finite()
        || step_seconds <= 0.0
        || !step_seconds.is_finite()
    {
        return vec![0.0_f32; bar_count];
    }

    let (bus_gain, voice_shares) = song.mix_factors();
    let fast_arps = song.fast_arp_group_map();
    let bucket_steps = total_swung / (bar_count as f64);
    let mut power = vec![0.0_f64; bar_count];

    for (voice_index, voice) in song.voices.iter().enumerate() {
        if fast_arps.suppressed_members.contains(&voice_index) {
            continue;
        }
        let fast_notes: Vec<MeshSeqNote>;
        let notes: &[MeshSeqNote] = if let Some(fast_group) = fast_arps.leaders.get(&voice_index) {
            let mut combined = Vec::new();
            for &member_index in &fast_group.members {
                if let Some(member) = song.voices.get(member_index) {
                    combined.extend_from_slice(&member.notes);
                }
            }
            fast_notes = MeshSeqSong::held_segments(&combined)
                .into_iter()
                .filter_map(|seg| {
                    let pitch = *seg.pitches.first()?;
                    Some(MeshSeqNote {
                        start_step: seg.start_step,
                        length_steps: seg.length_steps,
                        pitch,
                    })
                })
                .collect();
            &fast_notes
        } else {
            &voice.notes
        };
        if notes.is_empty() {
            continue;
        }
        let instrument = usize::from(voice.instrument);
        let recipe = instrument_recipe(instrument);
        let inst_level = f64::from(instrument_level(instrument));
        let voice_gain = bus_gain
            * voice_shares[voice_index]
            * MeshSeqSong::level_gain(voice.level)
            * inst_level;
        let decay_steps =
            f64::from(recipe.decay).max(MINIMUM_DECAY_SECONDS) * DECAY_TIME_SCALE / step_seconds;
        accumulate_voice_energy(
            notes,
            song,
            voice_gain,
            instrument,
            f64::from(recipe.sustain).min(MAX_VISUAL_SUSTAIN),
            decay_steps,
            bucket_steps,
            &mut power,
        );
    }

    if song.effective_drum_order().is_some() && song.pattern_steps() > 0 {
        let drum_gain =
            MeshSeqSong::level_gain(song.drums.level) * f64::from(SynthConstants::DRUM_LEVEL);
        let soft_scale_val = f64::from(SynthConstants::SOFT_HIT_GAIN);
        song.for_each_drum_hit(0..total_steps, |hit| {
            let raw_bucket = ((song.swung_step(hit.step) / total_swung) * (bar_count as f64))
                .clamp(0.0, (bar_count - 1) as f64) as usize;
            let soft_scale = if hit.is_soft { soft_scale_val } else { 1.0 };
            let amplitude =
                drum_gain * WaveformLoudness::drum_amplitude(usize::from(hit.sound)) * soft_scale;
            power[raw_bucket] += amplitude * amplitude;
        });
    }

    let energies: Vec<f64> = power.into_iter().map(f64::sqrt).collect();
    let max_energy =
        energies.iter().copied().fold(
            0.0_f64,
            |acc, v| if v.is_finite() { acc.max(v) } else { acc },
        );
    if max_energy <= 0.0 || !max_energy.is_finite() {
        return vec![0.0_f32; bar_count];
    }
    energies
        .into_iter()
        .map(|energy| {
            let normalized = (energy / max_energy) as f32;
            if normalized.is_finite() {
                normalized.clamp(0.0, 1.0)
            } else {
                0.0
            }
        })
        .collect()
}

#[allow(clippy::too_many_arguments)]
fn accumulate_voice_energy(
    notes: &[MeshSeqNote],
    song: &MeshSeqSong,
    voice_gain: f64,
    instrument: usize,
    sustain: f64,
    decay_steps: f64,
    bucket_steps: f64,
    power: &mut [f64],
) {
    let bar_count = power.len();
    let max_bucket = (bar_count - 1) as f64;
    let mut pitch_weights = [None::<(f64, f64)>; 128];
    for note in notes {
        let note_start = song.swung_step(note.start_step);
        let note_end = song.swung_step(note.start_step.saturating_add(note.length_steps));
        let first_bucket = (note_start / bucket_steps).floor().clamp(0.0, max_bucket) as usize;
        let last_bucket = ((note_end - BUCKET_END_EPSILON).max(note_start) / bucket_steps)
            .floor()
            .clamp(first_bucket as f64, max_bucket) as usize;
        let (onset_weight, body_weight) =
            if let Some(slot) = pitch_weights.get_mut(usize::from(note.pitch)) {
                *slot.get_or_insert_with(|| {
                    (
                        WaveformLoudness::amplitude_weight(instrument, note.pitch, true),
                        WaveformLoudness::amplitude_weight(instrument, note.pitch, false),
                    )
                })
            } else {
                (
                    WaveformLoudness::amplitude_weight(instrument, note.pitch, true),
                    WaveformLoudness::amplitude_weight(instrument, note.pitch, false),
                )
            };

        for (bucket, slot) in power
            .iter_mut()
            .enumerate()
            .take(last_bucket + 1)
            .skip(first_bucket)
        {
            let overlap_start = ((bucket as f64) * bucket_steps).max(note_start);
            let overlap_end = (((bucket + 1) as f64) * bucket_steps).min(note_end);
            let overlap = (overlap_end - overlap_start).max(0.0) / bucket_steps;
            if overlap <= 0.0 {
                continue;
            }

            let is_onset = bucket == first_bucket;
            let elapsed_steps = ((overlap_start + overlap_end) * 0.5 - note_start).max(0.0);
            let adsr = sustain + (1.0 - sustain) * (-elapsed_steps / decay_steps).exp();
            let envelope = if is_onset { 1.0 } else { SUSTAIN_SCALE * adsr };
            let spectral_amplitude = if is_onset { onset_weight } else { body_weight };
            let amplitude = voice_gain * spectral_amplitude * envelope;
            *slot += amplitude * amplitude * overlap;
        }
    }
}

pub fn encode_waveform_bars_le(bars: &[f32]) -> Vec<u8> {
    let mut out = Vec::with_capacity(bars.len() * 4);
    for &bar in bars {
        out.extend_from_slice(&bar.to_le_bytes());
    }
    out
}

pub fn decode_waveform_bars_le(bytes: &[u8]) -> Vec<f32> {
    bytes
        .as_chunks::<4>()
        .0
        .iter()
        .map(|&chunk| f32::from_le_bytes(chunk))
        .collect()
}
