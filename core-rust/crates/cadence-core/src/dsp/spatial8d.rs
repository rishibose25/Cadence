use std::f32::consts::{FRAC_PI_2, TAU};

use serde::{Deserialize, Serialize};

use crate::dsp::biquad::soft_limit;

pub const SPATIAL_8D_MIN_SPEED_HZ: f32 = 0.05;
pub const SPATIAL_8D_MAX_SPEED_HZ: f32 = 1.0;
const MAX_ITD_SECONDS: f32 = 0.00045; // 0.45 ms subtle Haas interaural delay
const DELAY_RING_LEN: usize = 64;

/// Configuration for the simulated "8D" stereo spatial-movement DSP effect.
///
/// This is a real-time stereo psychoacoustic spatializer (equal-power auto-panning,
/// subtle Haas interaural delay, and far-ear head-shadow rolloff) for local and
/// authorized audio tracks only. Headphones are recommended for best perception,
/// while speakers and mono routes remain clean and clipping-free.
#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct Spatial8dConfig {
    pub enabled: bool,
    /// Effect depth in `0.0..=1.0`.
    pub intensity: f32,
    /// Rotation frequency in Hz (`0.05..=1.0`).
    pub speed_hz: f32,
    /// True when the active output route is mono; forces clean neutral fallback.
    pub mono_output: bool,
}

impl Default for Spatial8dConfig {
    fn default() -> Self {
        Self {
            enabled: false,
            intensity: 0.55,
            speed_hz: 0.18,
            mono_output: false,
        }
    }
}

impl Spatial8dConfig {
    pub fn clamped(self) -> Self {
        Self {
            enabled: self.enabled,
            intensity: if self.intensity.is_finite() {
                self.intensity.clamp(0.0, 1.0)
            } else {
                0.0
            },
            speed_hz: if self.speed_hz.is_finite() {
                self.speed_hz.clamp(SPATIAL_8D_MIN_SPEED_HZ, SPATIAL_8D_MAX_SPEED_HZ)
            } else {
                0.18
            },
            mono_output: self.mono_output,
        }
    }

    pub fn is_active(self) -> bool {
        self.enabled && !self.mono_output && self.intensity > 0.001
    }
}

/// Real-time, allocation-free simulated 8D stereo spatial movement processor.
#[derive(Debug, Clone)]
pub struct Spatial8dProcessor {
    sample_rate_hz: f32,
    config: Spatial8dConfig,
    phase_rad: f32,
    delay_l: [f32; DELAY_RING_LEN],
    delay_r: [f32; DELAY_RING_LEN],
    delay_write_idx: usize,
    shadow_lp_l: f32,
    shadow_lp_r: f32,
}

impl Spatial8dProcessor {
    pub fn new(sample_rate_hz: u32) -> Self {
        Self {
            sample_rate_hz: sample_rate_hz.max(8_000) as f32,
            config: Spatial8dConfig::default(),
            phase_rad: 0.0,
            delay_l: [0.0; DELAY_RING_LEN],
            delay_r: [0.0; DELAY_RING_LEN],
            delay_write_idx: 0,
            shadow_lp_l: 0.0,
            shadow_lp_r: 0.0,
        }
    }

    pub fn set_sample_rate(&mut self, sample_rate_hz: u32) {
        let rate = sample_rate_hz.max(8_000) as f32;
        if (self.sample_rate_hz - rate).abs() > 1.0 {
            self.sample_rate_hz = rate;
            self.reset();
        }
    }

    pub fn update_config(&mut self, config: Spatial8dConfig) {
        let clamped = config.clamped();
        let was_active = self.config.is_active();
        self.config = clamped;
        if was_active && !clamped.is_active() {
            self.reset();
        }
    }

    pub fn config(&self) -> Spatial8dConfig {
        self.config
    }

    /// Resets LFO phase, Haas delay buffers, and head-shadow filter memory cleanly.
    pub fn reset(&mut self) {
        self.phase_rad = 0.0;
        self.delay_l = [0.0; DELAY_RING_LEN];
        self.delay_r = [0.0; DELAY_RING_LEN];
        self.delay_write_idx = 0;
        self.shadow_lp_l = 0.0;
        self.shadow_lp_r = 0.0;
    }

    /// Processes a mono buffer gracefully: neutral unity passthrough with anti-clipping safety.
    pub fn process_mono(&mut self, samples: &mut [f32]) {
        for sample in samples.iter_mut() {
            *sample = soft_limit(*sample);
        }
    }

    /// Processes interleaved stereo frames in-place with zero heap allocations.
    pub fn process_interleaved_stereo(&mut self, samples: &mut [f32]) {
        let cfg = self.config.clamped();
        if !cfg.enabled || cfg.intensity <= 0.001 {
            return;
        }

        // Graceful mono fallback: collapse spatial modulation to neutral center with safe limiting.
        if cfg.mono_output {
            for frame in samples.chunks_exact_mut(2) {
                let mono = 0.5 * (frame[0] + frame[1]);
                let safe = soft_limit(mono);
                frame[0] = safe;
                frame[1] = safe;
            }
            return;
        }

        let intensity = cfg.intensity;
        let phase_inc = TAU * cfg.speed_hz / self.sample_rate_hz;
        let max_delay_samples = (MAX_ITD_SECONDS * self.sample_rate_hz)
            .clamp(1.0, (DELAY_RING_LEN - 2) as f32);
        // Subtle single-pole low-pass coefficient (~4.5 kHz head shadow rolloff)
        let shadow_alpha = (1.0 - (-TAU * 4_500.0 / self.sample_rate_hz).exp()).clamp(0.05, 0.95);
        // Headroom compensation keeps peak levels comfortable when stereo energy shifts to one side.
        let headroom = 1.0 - 0.14 * intensity;

        for frame in samples.chunks_exact_mut(2) {
            let dry_l = frame[0];
            let dry_r = frame[1];

            // Record into short Haas delay ring
            self.delay_l[self.delay_write_idx] = dry_l;
            self.delay_r[self.delay_write_idx] = dry_r;

            let lfo = self.phase_rad.sin(); // -1.0 (left) .. +1.0 (right)
            self.phase_rad += phase_inc;
            if self.phase_rad >= TAU {
                self.phase_rad -= TAU;
            }

            // Pan angle in [0, PI/2] scaled by intensity around center (PI/4)
            let pan_offset = lfo * intensity * 0.85;
            let pan_angle = (0.5 + 0.5 * pan_offset).clamp(0.05, 0.95) * FRAC_PI_2;
            let pan_l = pan_angle.cos();
            let pan_r = pan_angle.sin();

            // Subtle Haas interaural delay on the opposite (far) ear
            let delay_l_samples = if pan_offset > 0.0 {
                (pan_offset * max_delay_samples).round() as usize
            } else {
                0
            };
            let delay_r_samples = if pan_offset < 0.0 {
                ((-pan_offset) * max_delay_samples).round() as usize
            } else {
                0
            };

            let read_l_idx = (self.delay_write_idx + DELAY_RING_LEN - delay_l_samples) % DELAY_RING_LEN;
            let read_r_idx = (self.delay_write_idx + DELAY_RING_LEN - delay_r_samples) % DELAY_RING_LEN;

            let delayed_l = self.delay_l[read_l_idx];
            let delayed_r = self.delay_r[read_r_idx];

            // Mild head-shadow low-pass on the attenuated side for natural "around-the-head" cue
            self.shadow_lp_l += shadow_alpha * (delayed_l - self.shadow_lp_l);
            self.shadow_lp_r += shadow_alpha * (delayed_r - self.shadow_lp_r);

            let far_l = (pan_offset.max(0.0) * intensity * 0.45).clamp(0.0, 0.5);
            let far_r = ((-pan_offset).max(0.0) * intensity * 0.45).clamp(0.0, 0.5);

            let shaped_l = delayed_l * (1.0 - far_l) + self.shadow_lp_l * far_l;
            let shaped_r = delayed_r * (1.0 - far_r) + self.shadow_lp_r * far_r;

            // Gentle crossfeed keeps the opposite ear natural rather than completely silent
            let mid = 0.5 * (shaped_l + shaped_r);
            let wet_l = (shaped_l * pan_l * 1.18 + mid * 0.14 * (1.0 - pan_l)) * headroom;
            let wet_r = (shaped_r * pan_r * 1.18 + mid * 0.14 * (1.0 - pan_r)) * headroom;

            let out_l = dry_l * (1.0 - intensity) + wet_l * intensity;
            let out_r = dry_r * (1.0 - intensity) + wet_r * intensity;

            frame[0] = soft_limit(out_l);
            frame[1] = soft_limit(out_r);

            self.delay_write_idx = (self.delay_write_idx + 1) % DELAY_RING_LEN;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bypass_leaves_stereo_samples_bit_identical() {
        let mut proc = Spatial8dProcessor::new(48_000);
        proc.update_config(Spatial8dConfig {
            enabled: false,
            intensity: 0.8,
            speed_hz: 0.3,
            mono_output: false,
        });
        let original = vec![0.25, -0.4, 0.5, 0.1, -0.3, 0.7];
        let mut buf = original.clone();
        proc.process_interleaved_stereo(&mut buf);
        assert_eq!(buf, original);
    }

    #[test]
    fn mono_fallback_keeps_channels_equal_and_bounded() {
        let mut proc = Spatial8dProcessor::new(48_000);
        proc.update_config(Spatial8dConfig {
            enabled: true,
            intensity: 1.0,
            speed_hz: 0.5,
            mono_output: true,
        });
        let mut buf = vec![0.8, 0.2, -0.6, -0.2, 1.5, 1.5];
        proc.process_interleaved_stereo(&mut buf);
        for frame in buf.chunks_exact(2) {
            assert!((frame[0] - frame[1]).abs() < 1e-6);
            assert!(frame[0].is_finite() && frame[0].abs() <= 1.0);
        }
    }

    #[test]
    fn active_8d_shifts_stereo_balance_without_clipping_hot_signal() {
        let mut proc = Spatial8dProcessor::new(48_000);
        proc.update_config(Spatial8dConfig {
            enabled: true,
            intensity: 0.9,
            speed_hz: 0.5, // quarter-cycle = 0.5s = 24000 frames
            mono_output: false,
        });

        let frames = 24_000;
        let mut buf = Vec::with_capacity(frames * 2);
        for i in 0..frames {
            let s = (TAU * 440.0 * i as f32 / 48_000.0).sin() * 0.98;
            buf.push(s);
            buf.push(s);
        }
        proc.process_interleaved_stereo(&mut buf);

        assert!(buf.iter().all(|s| s.is_finite() && s.abs() <= 1.0));
        // Over the first half-cycle (sin >= 0), right ear receives more energy than left ear.
        let energy_l: f32 = buf.chunks_exact(2).map(|f| f[0] * f[0]).sum();
        let energy_r: f32 = buf.chunks_exact(2).map(|f| f[1] * f[1]).sum();
        assert!(energy_r > energy_l * 1.15, "expected stereo pan energy shift");
    }
}
