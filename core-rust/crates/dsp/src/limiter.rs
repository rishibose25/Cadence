//! Stereo-linked zero-overshoot peak limiter with smooth exponential release
//! and denormal protection. Zero allocations and zero locks on the audio thread.

use crate::biquad::flush_denormal;

/// Stereo-linked brickwall peak limiter.
/// Uses instantaneous peak gain reduction (zero overshoot) paired with smooth
/// exponential release recovery so peaks never clip while stereo imaging stays locked.
#[derive(Debug, Clone, Copy)]
pub struct PeakLimiter {
    sample_rate_hz: f64,
    ceiling_linear: f64,
    release_coeff: f64,
    gain_env: f64,
    enabled: bool,
}

impl PeakLimiter {
    pub fn new(sample_rate_hz: u32) -> Self {
        let mut limiter = Self {
            sample_rate_hz: f64::from(sample_rate_hz.max(8_000)),
            ceiling_linear: db_to_linear(-0.3),
            release_coeff: 0.999,
            gain_env: 1.0,
            enabled: true,
        };
        limiter.configure(true, -0.3, 60.0);
        limiter
    }

    pub fn set_sample_rate(&mut self, sample_rate_hz: u32, release_ms: f32) {
        self.sample_rate_hz = f64::from(sample_rate_hz.max(8_000));
        self.update_release_coeff(release_ms);
    }

    pub fn configure(&mut self, enabled: bool, ceiling_db: f32, release_ms: f32) {
        self.enabled = enabled;
        let clamped_db = if ceiling_db.is_finite() {
            f64::from(ceiling_db.clamp(-6.0, -0.05))
        } else {
            -0.3
        };
        self.ceiling_linear = db_to_linear(clamped_db).clamp(0.1, 0.999);
        self.update_release_coeff(release_ms);
    }

    pub fn reset(&mut self) {
        self.gain_env = 1.0;
    }

    #[inline]
    pub fn ceiling_linear(&self) -> f64 {
        self.ceiling_linear
    }

    #[inline]
    pub fn current_gain_reduction_db(&self) -> f64 {
        20.0 * self.gain_env.clamp(1e-6, 1.0).log10()
    }

    #[inline]
    pub fn process_mono(&mut self, sample: f64) -> f64 {
        let x = flush_denormal(sample);
        if !self.enabled {
            return x;
        }
        let peak = x.abs();
        let g = self.step_envelope(peak);
        (x * g).clamp(-self.ceiling_linear, self.ceiling_linear)
    }

    #[inline]
    pub fn process_stereo(&mut self, left: f64, right: f64) -> (f64, f64) {
        let l = flush_denormal(left);
        let r = flush_denormal(right);
        if !self.enabled {
            return (l, r);
        }
        let peak = l.abs().max(r.abs());
        let g = self.step_envelope(peak);
        (
            (l * g).clamp(-self.ceiling_linear, self.ceiling_linear),
            (r * g).clamp(-self.ceiling_linear, self.ceiling_linear),
        )
    }

    #[inline]
    fn step_envelope(&mut self, peak: f64) -> f64 {
        let desired_gain = if peak > self.ceiling_linear && peak > 1e-12 {
            (self.ceiling_linear / peak).clamp(1e-6, 1.0)
        } else {
            1.0
        };

        if desired_gain < self.gain_env {
            // Instant attack prevents any transient overshoot past ceiling.
            self.gain_env = desired_gain;
        } else {
            // Smooth exponential release avoids harsh distortion or pumping.
            let next = self.release_coeff * self.gain_env + (1.0 - self.release_coeff) * desired_gain;
            self.gain_env = if (1.0 - next).abs() < 1e-9 && desired_gain >= 1.0 {
                1.0
            } else {
                next.clamp(1e-6, 1.0)
            };
        }
        self.gain_env
    }

    fn update_release_coeff(&mut self, release_ms: f32) {
        let safe_ms = if release_ms.is_finite() {
            f64::from(release_ms.clamp(10.0, 500.0))
        } else {
            60.0
        };
        let release_frames = (self.sample_rate_hz * safe_ms / 1000.0).max(1.0);
        self.release_coeff = (-1.0 / release_frames).exp();
    }
}

#[inline]
pub fn db_to_linear(db: f64) -> f64 {
    if !db.is_finite() {
        return 1.0;
    }
    10.0_f64.powf(db / 20.0)
}
