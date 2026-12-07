//! RBJ biquad filter design (f64 precision), Transposed Direct Form II processing,
//! denormal flushing, analytical frequency-response evaluation, and per-frame
//! coefficient smoothing.

use std::f64::consts::PI;

use serde::{Deserialize, Serialize};

/// Flush values below this magnitude to exact zero to prevent x86/ARM subnormal stalls.
pub const DENORMAL_THRESHOLD: f64 = 1e-24;

/// Standard 10-band ISO graphic/parametric EQ center frequencies in Hz.
pub const EQ_BAND_FREQS_HZ: [f32; 10] = [
    31.0, 62.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0,
];

/// Default octave-band Q for 10-band graphic EQ (`sqrt(2)` ≈ 1.4142).
pub const DEFAULT_BAND_Q: f32 = 1.414_213_5;

/// Supported second-order IIR filter topologies.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
#[repr(u8)]
pub enum EqFilterKind {
    Peaking = 0,
    LowShelf = 1,
    HighShelf = 2,
}

impl EqFilterKind {
    pub fn from_u8(raw: u8) -> Self {
        match raw {
            1 => Self::LowShelf,
            2 => Self::HighShelf,
            _ => Self::Peaking,
        }
    }
}

/// Normalized biquad transfer-function coefficients:
/// `H(z) = (b0 + b1*z^-1 + b2*z^-2) / (1 + a1*z^-1 + a2*z^-2)`.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct BiquadCoeffs {
    pub b0: f64,
    pub b1: f64,
    pub b2: f64,
    pub a1: f64,
    pub a2: f64,
}

impl Default for BiquadCoeffs {
    fn default() -> Self {
        Self::unity()
    }
}

impl BiquadCoeffs {
    #[inline]
    pub const fn unity() -> Self {
        Self {
            b0: 1.0,
            b1: 0.0,
            b2: 0.0,
            a1: 0.0,
            a2: 0.0,
        }
    }

    #[inline]
    pub fn is_unity(&self) -> bool {
        (self.b0 - 1.0).abs() < 1e-12
            && self.b1.abs() < 1e-12
            && self.b2.abs() < 1e-12
            && self.a1.abs() < 1e-12
            && self.a2.abs() < 1e-12
    }

    /// Jury stability criterion for a normalized 2nd-order denominator `1 + a1*z^-1 + a2*z^-2`.
    #[inline]
    pub fn is_stable(&self) -> bool {
        self.b0.is_finite()
            && self.b1.is_finite()
            && self.b2.is_finite()
            && self.a1.is_finite()
            && self.a2.is_finite()
            && self.a2.abs() < 0.999_999
            && self.a1.abs() < (1.0 + self.a2 - 1e-9)
    }

    /// Designs RBJ biquad coefficients in `f64` precision.
    pub fn design(
        kind: EqFilterKind,
        sample_rate_hz: f64,
        center_hz: f64,
        q: f64,
        gain_db: f64,
    ) -> Self {
        if !sample_rate_hz.is_finite()
            || sample_rate_hz < 8_000.0
            || !center_hz.is_finite()
            || center_hz <= 0.0
            || !q.is_finite()
            || !gain_db.is_finite()
            || gain_db.abs() < 1e-4
        {
            return Self::unity();
        }

        // Guard against Nyquist singularity.
        let max_freq = sample_rate_hz * 0.49;
        if center_hz >= max_freq {
            return Self::unity();
        }

        let safe_q = q.clamp(0.1, 18.0);
        let safe_gain = gain_db.clamp(-24.0, 24.0);
        let a = 10.0_f64.powf(safe_gain / 40.0);
        let w0 = 2.0 * PI * center_hz / sample_rate_hz;
        let cos_w0 = w0.cos();
        let sin_w0 = w0.sin();

        let (b0, b1, b2, a0, a1, a2) = match kind {
            EqFilterKind::Peaking => {
                let alpha = sin_w0 / (2.0 * safe_q);
                (
                    1.0 + alpha * a,
                    -2.0 * cos_w0,
                    1.0 - alpha * a,
                    1.0 + alpha / a,
                    -2.0 * cos_w0,
                    1.0 - alpha / a,
                )
            }
            EqFilterKind::LowShelf => {
                // Shelf slope parameterized by Q: alpha = sin(w0) / (2 * Q)
                let alpha = sin_w0 / (2.0 * safe_q);
                let two_sqrt_a_alpha = 2.0 * a.sqrt() * alpha;
                (
                    a * ((a + 1.0) - (a - 1.0) * cos_w0 + two_sqrt_a_alpha),
                    2.0 * a * ((a - 1.0) - (a + 1.0) * cos_w0),
                    a * ((a + 1.0) - (a - 1.0) * cos_w0 - two_sqrt_a_alpha),
                    (a + 1.0) + (a - 1.0) * cos_w0 + two_sqrt_a_alpha,
                    -2.0 * ((a - 1.0) + (a + 1.0) * cos_w0),
                    (a + 1.0) + (a - 1.0) * cos_w0 - two_sqrt_a_alpha,
                )
            }
            EqFilterKind::HighShelf => {
                let alpha = sin_w0 / (2.0 * safe_q);
                let two_sqrt_a_alpha = 2.0 * a.sqrt() * alpha;
                (
                    a * ((a + 1.0) + (a - 1.0) * cos_w0 + two_sqrt_a_alpha),
                    -2.0 * a * ((a - 1.0) + (a + 1.0) * cos_w0),
                    a * ((a + 1.0) + (a - 1.0) * cos_w0 - two_sqrt_a_alpha),
                    (a + 1.0) - (a - 1.0) * cos_w0 + two_sqrt_a_alpha,
                    2.0 * ((a - 1.0) - (a + 1.0) * cos_w0),
                    (a + 1.0) - (a - 1.0) * cos_w0 - two_sqrt_a_alpha,
                )
            }
        };

        if !a0.is_finite() || a0.abs() < 1e-15 {
            return Self::unity();
        }

        let coeffs = Self {
            b0: b0 / a0,
            b1: b1 / a0,
            b2: b2 / a0,
            a1: a1 / a0,
            a2: a2 / a0,
        };
        if coeffs.is_stable() {
            coeffs
        } else {
            Self::unity()
        }
    }

    /// Exact analytical linear magnitude `|H(e^{j*2*pi*f/fs})|` at `freq_hz`.
    pub fn magnitude_at(&self, freq_hz: f64, sample_rate_hz: f64) -> f64 {
        if sample_rate_hz <= 0.0 || freq_hz < 0.0 {
            return 1.0;
        }
        let w = 2.0 * PI * freq_hz / sample_rate_hz;
        let cos_w = w.cos();
        let sin_w = w.sin();
        let cos_2w = (2.0 * w).cos();
        let sin_2w = (2.0 * w).sin();

        let num_re = self.b0 + self.b1 * cos_w + self.b2 * cos_2w;
        let num_im = -self.b1 * sin_w - self.b2 * sin_2w;
        let den_re = 1.0 + self.a1 * cos_w + self.a2 * cos_2w;
        let den_im = -self.a1 * sin_w - self.a2 * sin_2w;

        let num_sq = num_re * num_re + num_im * num_im;
        let den_sq = den_re * den_re + den_im * den_im;
        if den_sq <= 1e-30 {
            return 1.0;
        }
        (num_sq / den_sq).sqrt()
    }

    /// Exact analytical magnitude response in dB at `freq_hz`.
    pub fn magnitude_db_at(&self, freq_hz: f64, sample_rate_hz: f64) -> f64 {
        let mag = self.magnitude_at(freq_hz, sample_rate_hz).max(1e-12);
        20.0 * mag.log10()
    }
}

#[inline]
pub fn flush_denormal(x: f64) -> f64 {
    if !x.is_finite() || x.abs() < DENORMAL_THRESHOLD {
        0.0
    } else {
        x
    }
}

#[inline]
pub fn sanitize_sample(x: f32) -> f64 {
    if x.is_finite() {
        f64::from(x)
    } else {
        0.0
    }
}

/// Per-channel Transposed Direct Form II state with denormal protection.
#[derive(Debug, Clone, Copy, Default)]
struct ChannelDelay {
    z1: f64,
    z2: f64,
}

impl ChannelDelay {
    #[inline]
    fn reset(&mut self) {
        self.z1 = 0.0;
        self.z2 = 0.0;
    }

    #[inline]
    fn process(&mut self, x: f64, c: &BiquadCoeffs) -> f64 {
        let y = c.b0 * x + self.z1;
        let next_z1 = c.b1 * x - c.a1 * y + self.z2;
        let next_z2 = c.b2 * x - c.a2 * y;
        self.z1 = flush_denormal(next_z1);
        self.z2 = flush_denormal(next_z2);
        flush_denormal(y)
    }
}

/// Stereo/mono biquad filter with per-frame linear coefficient smoothing to prevent
/// zipper noise during real-time EQ adjustments.
#[derive(Debug, Clone, Copy)]
pub struct SmoothedBiquad {
    current: BiquadCoeffs,
    target: BiquadCoeffs,
    step: BiquadCoeffs,
    remaining_steps: u32,
    channels: [ChannelDelay; 2],
}

impl Default for SmoothedBiquad {
    fn default() -> Self {
        Self::new()
    }
}

impl SmoothedBiquad {
    pub const fn new() -> Self {
        Self {
            current: BiquadCoeffs::unity(),
            target: BiquadCoeffs::unity(),
            step: BiquadCoeffs {
                b0: 0.0,
                b1: 0.0,
                b2: 0.0,
                a1: 0.0,
                a2: 0.0,
            },
            remaining_steps: 0,
            channels: [ChannelDelay { z1: 0.0, z2: 0.0 }; 2],
        }
    }

    #[inline]
    pub fn current_coeffs(&self) -> BiquadCoeffs {
        self.current
    }

    #[inline]
    pub fn target_coeffs(&self) -> BiquadCoeffs {
        self.target
    }

    /// Immediately snaps coefficients to `target` without ramping (used on init/reset).
    pub fn snap_to(&mut self, target: BiquadCoeffs) {
        let safe = if target.is_stable() {
            target
        } else {
            BiquadCoeffs::unity()
        };
        self.current = safe;
        self.target = safe;
        self.remaining_steps = 0;
    }

    /// Smoothly transitions coefficients to `target` over `ramp_frames` frames.
    pub fn set_target(&mut self, target: BiquadCoeffs, ramp_frames: u32) {
        let safe = if target.is_stable() {
            target
        } else {
            BiquadCoeffs::unity()
        };
        self.target = safe;
        if ramp_frames <= 1 {
            self.current = safe;
            self.remaining_steps = 0;
            return;
        }
        let inv = 1.0 / f64::from(ramp_frames);
        self.step = BiquadCoeffs {
            b0: (safe.b0 - self.current.b0) * inv,
            b1: (safe.b1 - self.current.b1) * inv,
            b2: (safe.b2 - self.current.b2) * inv,
            a1: (safe.a1 - self.current.a1) * inv,
            a2: (safe.a2 - self.current.a2) * inv,
        };
        self.remaining_steps = ramp_frames;
    }

    pub fn reset_state(&mut self) {
        self.channels[0].reset();
        self.channels[1].reset();
    }

    #[inline]
    pub fn is_idle_unity(&self) -> bool {
        self.remaining_steps == 0 && self.current.is_unity()
    }

    #[inline]
    fn advance_smoothing(&mut self) {
        if self.remaining_steps == 0 {
            return;
        }
        self.remaining_steps -= 1;
        if self.remaining_steps == 0 {
            self.current = self.target;
            return;
        }
        let candidate = BiquadCoeffs {
            b0: self.current.b0 + self.step.b0,
            b1: self.current.b1 + self.step.b1,
            b2: self.current.b2 + self.step.b2,
            a1: self.current.a1 + self.step.a1,
            a2: self.current.a2 + self.step.a2,
        };
        // Guard against any intermediate instability when changing both freq and Q drastically.
        if candidate.is_stable() {
            self.current = candidate;
        } else {
            self.current = self.target;
            self.remaining_steps = 0;
        }
    }

    #[inline]
    pub fn process_mono(&mut self, sample: f64) -> f64 {
        self.advance_smoothing();
        if self.is_idle_unity() {
            return sample;
        }
        self.channels[0].process(sample, &self.current)
    }

    #[inline]
    pub fn process_stereo(&mut self, left: f64, right: f64) -> (f64, f64) {
        self.advance_smoothing();
        if self.is_idle_unity() {
            return (left, right);
        }
        let l = self.channels[0].process(left, &self.current);
        let r = self.channels[1].process(right, &self.current);
        (l, r)
    }
}
