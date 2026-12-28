use std::f64::consts::TAU;

use super::dsp::{Biquad, BiquadKind, WaveTableBank, Waveform};

#[derive(Debug, Clone)]
pub struct ActiveDrum {
    pub sound: u8,
    pub gain: f32,
    elapsed_samples: usize,
    pub total_samples: usize,
    phase_a: f64,
    noise_cursor: usize,
    filter: Option<Biquad>,
    sample_rate: f64,
}

impl ActiveDrum {
    const ENV_FLOOR: f64 = 0.0001;
    const DEFAULT_STOP_PADDING: f64 = 0.05;
    const DEFAULT_WEB_AUDIO_HIGHPASS_Q: f64 = 1.0;

    pub fn new(sound: u8, gain: f32, sample_rate: f64, noise_offset: usize) -> Self {
        let (body_duration, filter) = match sound {
            0 => (0.31, None),
            1 => (
                0.17,
                Some(Biquad::new(
                    BiquadKind::Highpass,
                    1200.0,
                    Self::DEFAULT_WEB_AUDIO_HIGHPASS_Q,
                    sample_rate,
                )),
            ),
            2 => (
                0.045,
                Some(Biquad::new(
                    BiquadKind::Highpass,
                    7000.0,
                    Self::DEFAULT_WEB_AUDIO_HIGHPASS_Q,
                    sample_rate,
                )),
            ),
            3 => (
                0.3,
                Some(Biquad::new(
                    BiquadKind::Highpass,
                    7000.0,
                    Self::DEFAULT_WEB_AUDIO_HIGHPASS_Q,
                    sample_rate,
                )),
            ),
            4 => (
                0.21,
                Some(Biquad::new(BiquadKind::Bandpass, 1400.0, 1.2, sample_rate)),
            ),
            5 => (
                0.08,
                Some(Biquad::new(
                    BiquadKind::Bandpass,
                    392.0 * 1.5,
                    1.4,
                    sample_rate,
                )),
            ),
            6 => (
                0.08,
                Some(Biquad::new(
                    BiquadKind::Bandpass,
                    587.0 * 1.5,
                    1.4,
                    sample_rate,
                )),
            ),
            _ => (
                1.1,
                Some(Biquad::new(
                    BiquadKind::Highpass,
                    4500.0,
                    Self::DEFAULT_WEB_AUDIO_HIGHPASS_Q,
                    sample_rate,
                )),
            ),
        };

        let total_samples =
            (((body_duration + Self::DEFAULT_STOP_PADDING) * sample_rate).round() as usize).max(1);

        Self {
            sound,
            gain,
            elapsed_samples: 0,
            total_samples,
            phase_a: 0.0,
            noise_cursor: noise_offset,
            filter,
            sample_rate,
        }
    }

    pub fn elapsed_samples(&self) -> usize {
        self.elapsed_samples
    }

    pub fn is_finished(&self) -> bool {
        self.elapsed_samples >= self.total_samples
    }

    pub fn current_activity_estimate(&self) -> f32 {
        let progress = (self.elapsed_samples as f64) / (self.total_samples as f64);
        self.gain * ((1.0 - progress).max(0.0) as f32)
    }

    pub fn next_sample(&mut self, noise: &[f32]) -> f32 {
        if self.is_finished() {
            return 0.0;
        }
        let t = (self.elapsed_samples as f64) / self.sample_rate;
        self.elapsed_samples += 1;

        let raw = match self.sound {
            0 => self.render_kick(t),
            1 => {
                let n = self.next_noise_sample(noise);
                self.render_snare(t, n)
            }
            2 => {
                let n = self.next_noise_sample(noise);
                self.render_hat(t, 0.045, n)
            }
            3 => {
                let n = self.next_noise_sample(noise);
                self.render_hat(t, 0.3, n)
            }
            4 => {
                let n = self.next_noise_sample(noise);
                self.render_clap(t, n)
            }
            5 => self.render_block(t, 392.0),
            6 => self.render_block(t, 587.0),
            _ => {
                let n = self.next_noise_sample(noise);
                self.render_crash(t, n)
            }
        };

        (raw as f32) * self.gain
    }

    fn next_noise_sample(&mut self, noise: &[f32]) -> f32 {
        if noise.is_empty() {
            return 0.0;
        }
        let idx = self.noise_cursor % noise.len();
        self.noise_cursor = self.noise_cursor.wrapping_add(1);
        noise[idx]
    }

    fn render_kick(&mut self, t: f64) -> f64 {
        let freq = Self::exp_ramp(150.0, 45.0, t, 0.12);
        self.phase_a = (self.phase_a + freq / self.sample_rate) % 1.0;
        let osc = (TAU * self.phase_a).sin();
        osc * Self::attack_decay_envelope(t, 0.001, 0.9, 0.3)
    }

    fn render_snare(&mut self, t: f64, noise: f32) -> f64 {
        let filtered = f64::from(self.filter.as_mut().map_or(noise, |f| f.process(noise)));
        let noise_part = filtered * Self::attack_decay_envelope(t, 0.001, 0.42, 0.16);

        let tone_freq = Self::exp_ramp(220.0, 160.0, t, 0.05);
        self.phase_a = (self.phase_a + tone_freq / self.sample_rate) % 1.0;
        let tri = if self.phase_a < 0.5 {
            4.0 * self.phase_a - 1.0
        } else {
            3.0 - 4.0 * self.phase_a
        };
        let tone_part = tri * Self::attack_decay_envelope(t, 0.001, 0.32, 0.07);
        noise_part + tone_part
    }

    fn render_hat(&mut self, t: f64, decay: f64, noise: f32) -> f64 {
        let filtered = f64::from(self.filter.as_mut().map_or(noise, |f| f.process(noise)));
        filtered * Self::attack_decay_envelope(t, 0.001, 0.26, decay)
    }

    fn render_clap(&mut self, t: f64, noise: f32) -> f64 {
        let filtered = f64::from(self.filter.as_mut().map_or(noise, |f| f.process(noise)));
        let env = if t < 0.011 {
            Self::exp_ramp(0.5, 0.06, t, 0.009)
        } else if t < 0.022 {
            Self::exp_ramp(0.5, 0.06, t - 0.011, 0.009)
        } else if t < 0.031 {
            Self::exp_ramp(0.5, 0.06, t - 0.022, 0.009)
        } else if t < 0.2 {
            Self::exp_ramp(0.4, Self::ENV_FLOOR, t - 0.031, 0.2 - 0.031)
        } else {
            0.0
        };
        filtered * env
    }

    fn render_block(&mut self, t: f64, base_freq: f64) -> f64 {
        let freq = Self::exp_ramp(base_freq * 1.06, base_freq, t, 0.012);
        let dt = freq / self.sample_rate;
        self.phase_a = (self.phase_a + dt) % 1.0;
        let sq = WaveTableBank::oscillator_sample(self.phase_a, dt, Waveform::Square, None);
        let filtered = f64::from(self.filter.as_mut().map_or(sq, |f| f.process(sq)));
        filtered * Self::attack_decay_envelope(t, 0.001, 0.55, 0.07)
    }

    fn render_crash(&mut self, t: f64, noise: f32) -> f64 {
        let filtered = f64::from(self.filter.as_mut().map_or(noise, |f| f.process(noise)));
        filtered * Self::attack_decay_envelope(t, 0.003, 0.28, 1.1)
    }

    fn attack_decay_envelope(time: f64, attack: f64, peak: f64, decay: f64) -> f64 {
        if time < attack {
            return Self::exp_ramp(Self::ENV_FLOOR, peak, time, attack);
        }
        let decay_time = time - attack;
        if decay_time >= decay {
            return 0.0;
        }
        Self::exp_ramp(peak, Self::ENV_FLOOR, decay_time, decay)
    }

    fn exp_ramp(start: f64, end: f64, time: f64, duration: f64) -> f64 {
        if duration <= 0.0 {
            return end;
        }
        let ratio = (time / duration).clamp(0.0, 1.0);
        start * (end / start).powf(ratio)
    }
}
