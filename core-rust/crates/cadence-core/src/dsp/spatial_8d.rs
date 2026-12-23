use std::f32::consts::{FRAC_PI_2, PI};
use std::sync::atomic::Ordering;

use crate::dsp::biquad::{soft_limit, AtomicDspParams};

const MAX_DELAY_FRAMES: usize = 128;

/// Simulated stereo spatial-movement DSP processor ("8D audio effect").
///
/// Applies smooth constant-power panning rotation paired with subtle interaural
/// micro-delay cues, anti-click wet/dry ramping, mono fallback, and soft-limiting
/// headroom protection. Strictly for local/authorized audio streams.
#[derive(Debug, Clone)]
pub struct Spatial8DProcessor {
    sample_rate_hz: f32,
    enabled: bool,
    intensity: f32,
    speed_hz: f32,
    phase_rad: f32,
    wet_mix: f32,
    delay_l: [f32; MAX_DELAY_FRAMES],
    delay_r: [f32; MAX_DELAY_FRAMES],
    delay_write_idx: usize,
    last_generation: u32,
    last_reset_counter: u32,
}

impl Spatial8DProcessor {
    pub fn new(sample_rate_hz: u32) -> Self {
        Self {
            sample_rate_hz: sample_rate_hz.max(8_000) as f32,
            enabled: false,
            intensity: 0.65,
            speed_hz: 0.25,
            phase_rad: 0.0,
            wet_mix: 0.0,
            delay_l: [0.0; MAX_DELAY_FRAMES],
            delay_r: [0.0; MAX_DELAY_FRAMES],
            delay_write_idx: 0,
            last_generation: 0,
            last_reset_counter: 0,
        }
    }

    pub fn set_sample_rate(&mut self, sample_rate_hz: u32) {
        let rate = sample_rate_hz.max(8_000) as f32;
        if (self.sample_rate_hz - rate).abs() > 1.0 {
            self.sample_rate_hz = rate;
            self.reset_delay_and_phase();
        }
    }

    pub fn configure(&mut self, enabled: bool, intensity: f32, speed_hz: f32) {
        self.enabled = enabled;
        self.intensity = if intensity.is_finite() {
            intensity.clamp(0.0, 1.0)
        } else {
            0.0
        };
        self.speed_hz = if speed_hz.is_finite() {
            speed_hz.clamp(0.05, 1.50)
        } else {
            0.25
        };
    }

    pub fn bypass_reset(&mut self) {
        self.enabled = false;
        self.wet_mix = 0.0;
        self.reset_delay_and_phase();
    }

    pub fn reset_delay_and_phase(&mut self) {
        self.phase_rad = 0.0;
        self.delay_l.fill(0.0);
        self.delay_r.fill(0.0);
        self.delay_write_idx = 0;
    }

    pub fn phase_rad(&self) -> f32 {
        self.phase_rad
    }

    pub fn wet_mix(&self) -> f32 {
        self.wet_mix
    }

    pub fn is_enabled(&self) -> bool {
        self.enabled
    }

    pub fn sync_from_atomics(&mut self, params: &AtomicDspParams) {
        let reset_cnt = params.spatial_8d_reset_counter.load(Ordering::Acquire);
        if reset_cnt != self.last_reset_counter {
            self.last_reset_counter = reset_cnt;
            self.bypass_reset();
        }

        let gen = params.generation.load(Ordering::Acquire);
        if gen == self.last_generation {
            return;
        }
        self.last_generation = gen;
        let enabled = params.spatial_8d_enabled.load(Ordering::Relaxed);
        let intensity = params.spatial_8d_intensity_milli.load(Ordering::Relaxed) as f32 / 1000.0;
        let speed_hz = params.spatial_8d_speed_mhz.load(Ordering::Relaxed) as f32 / 1000.0;
        self.configure(enabled, intensity, speed_hz);
    }

    /// Processes interleaved stereo PCM samples (`[L, R, L, R, ...]`) in place.
    pub fn process_stereo_interleaved(&mut self, samples: &mut [f32]) {
        if samples.len() < 2 {
            return;
        }
        let ramp_step = 1.0 / (self.sample_rate_hz * 0.012).max(1.0);
        let phase_step = (2.0 * PI * self.speed_hz) / self.sample_rate_hz;
        let max_itd_samples = (self.sample_rate_hz * 0.00065).min((MAX_DELAY_FRAMES - 4) as f32);

        for frame in samples.chunks_exact_mut(2) {
            let dry_l = if frame[0].is_finite() { frame[0] } else { 0.0 };
            let dry_r = if frame[1].is_finite() { frame[1] } else { 0.0 };

            let target_wet = if self.enabled && self.intensity > 0.001 {
                1.0
            } else {
                0.0
            };
            if self.wet_mix < target_wet {
                self.wet_mix = (self.wet_mix + ramp_step).min(target_wet);
            } else if self.wet_mix > target_wet {
                self.wet_mix = (self.wet_mix - ramp_step).max(target_wet);
            }

            self.delay_l[self.delay_write_idx] = dry_l;
            self.delay_r[self.delay_write_idx] = dry_r;

            if self.wet_mix <= 0.0001 {
                self.delay_write_idx = (self.delay_write_idx + 1) % MAX_DELAY_FRAMES;
                frame[0] = soft_limit(dry_l);
                frame[1] = soft_limit(dry_r);
                continue;
            }

            let pan = self.phase_rad.sin() * self.intensity;
            let front_depth = 0.5 + 0.5 * self.phase_rad.cos();

            // Constant-power stereo focus bounded safely so opposite side never vanishes uncomfortably
            let pan_angle = (pan * 0.36 + 0.5) * FRAC_PI_2;
            let focus_l = pan_angle.cos() * std::f32::consts::SQRT_2 * 0.85;
            let focus_r = pan_angle.sin() * std::f32::consts::SQRT_2 * 0.85;

            let itd_l = ((pan.max(0.0)) * max_itd_samples).max(0.0);
            let itd_r = (((-pan).max(0.0)) * max_itd_samples).max(0.0);
            let delayed_l = read_fractional(&self.delay_l, self.delay_write_idx, itd_l);
            let delayed_r = read_fractional(&self.delay_r, self.delay_write_idx, itd_r);

            // Mild front/back warmth and cross-feed, attenuated for safe headroom
            let cross = 0.14 * self.intensity * (1.0 - 0.35 * front_depth);
            let headroom = 1.0 - 0.18 * self.intensity;
            let wet_l = (delayed_l * focus_l + delayed_r * cross) * headroom;
            let wet_r = (delayed_r * focus_r + delayed_l * cross) * headroom;

            let mix = self.wet_mix;
            let out_l = dry_l * (1.0 - mix) + wet_l * mix;
            let out_r = dry_r * (1.0 - mix) + wet_r * mix;

            frame[0] = soft_limit(out_l);
            frame[1] = soft_limit(out_r);

            self.phase_rad = (self.phase_rad + phase_step) % (2.0 * PI);
            self.delay_write_idx = (self.delay_write_idx + 1) % MAX_DELAY_FRAMES;
        }
    }

    /// Graceful mono fallback: avoids spatial phase cancellation on 1-channel output while
    /// preserving headroom safety and advancing bypass/ramp state cleanly.
    pub fn process_mono_in_place(&mut self, samples: &mut [f32]) {
        if samples.is_empty() {
            return;
        }
        let ramp_step = 1.0 / (self.sample_rate_hz * 0.012).max(1.0);
        let phase_step = (2.0 * PI * self.speed_hz) / self.sample_rate_hz;

        for sample in samples.iter_mut() {
            let dry = if sample.is_finite() { *sample } else { 0.0 };
            let target_wet = if self.enabled && self.intensity > 0.001 {
                1.0
            } else {
                0.0
            };
            if self.wet_mix < target_wet {
                self.wet_mix = (self.wet_mix + ramp_step).min(target_wet);
            } else if self.wet_mix > target_wet {
                self.wet_mix = (self.wet_mix - ramp_step).max(target_wet);
            }

            // On mono outputs, keep gentle spatial depth modulation without stereo panning cancellation
            let depth_mod = 1.0 - (0.06 * self.intensity * self.wet_mix * (0.5 - 0.5 * self.phase_rad.cos()));
            *sample = soft_limit(dry * depth_mod);
            self.phase_rad = (self.phase_rad + phase_step) % (2.0 * PI);
        }
    }
}

#[inline]
fn read_fractional(buf: &[f32; MAX_DELAY_FRAMES], write_idx: usize, delay_samples: f32) -> f32 {
    let clamped = delay_samples.clamp(0.0, (MAX_DELAY_FRAMES - 2) as f32);
    let idx_a = clamped.floor() as usize;
    let frac = clamped - idx_a as f32;
    let pos_a = (write_idx + MAX_DELAY_FRAMES - idx_a) % MAX_DELAY_FRAMES;
    let pos_b = (write_idx + MAX_DELAY_FRAMES - (idx_a + 1)) % MAX_DELAY_FRAMES;
    buf[pos_a] * (1.0 - frac) + buf[pos_b] * frac
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn spatial_8d_enable_disable_and_bypass_reset_behavior() {
        let mut proc = Spatial8DProcessor::new(48_000);
        assert!(!proc.is_enabled());
        assert_eq!(proc.wet_mix(), 0.0);

        let mut dry = vec![0.4f32, 0.4f32, -0.3f32, -0.3f32];
        let mut bypassed = dry.clone();
        proc.process_stereo_interleaved(&mut bypassed);
        for (a, b) in dry.iter().zip(bypassed.iter()) {
            assert!((a - b).abs() < 1e-4, "disabled 8D must stay transparent");
        }

        proc.configure(true, 0.85, 0.75);
        let mut active_buf = vec![0.4f32; 4096];
        proc.process_stereo_interleaved(&mut active_buf);
        assert!(proc.wet_mix() > 0.9);
        assert!(proc.phase_rad() > 0.0);

        proc.bypass_reset();
        assert!(!proc.is_enabled());
        assert_eq!(proc.wet_mix(), 0.0);
        assert_eq!(proc.phase_rad(), 0.0);
        proc.process_stereo_interleaved(&mut dry);
        assert!((dry[0] - 0.4).abs() < 1e-4);
    }

    #[test]
    fn spatial_8d_mono_fallback_preserves_signal_without_cancellation() {
        let mut proc = Spatial8DProcessor::new(48_000);
        proc.configure(true, 1.0, 0.5);
        let mut mono: Vec<f32> = (0..2048)
            .map(|i| (2.0 * PI * 220.0 * i as f32 / 48_000.0).sin() * 0.5)
            .collect();
        let rms_in: f32 = (mono.iter().map(|s| s * s).sum::<f32>() / mono.len() as f32).sqrt();
        proc.process_mono_in_place(&mut mono);
        let rms_out: f32 = (mono.iter().map(|s| s * s).sum::<f32>() / mono.len() as f32).sqrt();

        assert!(mono.iter().all(|s| s.is_finite() && s.abs() <= 1.0));
        assert!(rms_out > rms_in * 0.9, "mono fallback must preserve signal without cancellation");
    }

    #[test]
    fn spatial_8d_prevents_clipping_at_maximum_intensity() {
        let mut proc = Spatial8DProcessor::new(48_000);
        proc.configure(true, 1.0, 1.5);
        let mut loud = vec![0.98f32; 4096];
        proc.process_stereo_interleaved(&mut loud);
        assert!(loud.iter().all(|s| s.is_finite() && s.abs() <= 1.0));
    }
}
