//! Multi-channel linked (`1..=16` channels) post-mix headroom and peak limiter.
//!
//! Correlated crossfade sums can exceed `0 dBFS` by up to `+3.01 dB` (EqualPower)
//! or `+6.02 dB` on hot masters. This limiter applies a single scalar gain
//! reduction across all channels per frame so inter-channel spatial level ratios
//! (ILD) are preserved identically.
//!
//! Below `threshold_db` (default `-1.0 dBFS`), gain reduction is strictly `1.0`
//! (transparent unity pass-through), guaranteeing endpoint exactness within `1e-6`.

use crate::gain::{db_to_linear_f64, flush_denormal, sanitize_sample};
use crate::MAX_CHANNELS;

/// Maximum supported lookahead delay in frames (5.33 ms @ 48 kHz).
pub const MAX_LOOKAHEAD_FRAMES: usize = 256;

/// Operating mode for [`MixLimiter`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum LimiterMode {
    /// Zero-latency transparent peak follower + C1 smooth tanh ceiling above threshold.
    /// Signals below `threshold_db` pass bit-exact with 0 frames of latency.
    SoftZeroLatency,
    /// Preallocated multi-channel lookahead limiter (`1..=MAX_LOOKAHEAD_FRAMES`).
    /// Anticipates transients smoothly before they reach the output while preserving
    /// unity pass-through below `threshold_db`.
    Lookahead { frames: usize },
}

/// Configuration for [`MixLimiter`].
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct LimiterConfig {
    pub enabled: bool,
    pub mode: LimiterMode,
    /// Knee onset in dBFS below which the limiter is strictly transparent (`gain == 1.0`).
    pub threshold_db: f32,
    /// Absolute maximum output ceiling in dBFS (`ceiling_db > threshold_db`).
    pub ceiling_db: f32,
    /// Release time constant in milliseconds.
    pub release_ms: f32,
}

impl Default for LimiterConfig {
    fn default() -> Self {
        Self {
            enabled: true,
            mode: LimiterMode::SoftZeroLatency,
            threshold_db: -1.0,
            ceiling_db: -0.1,
            release_ms: 60.0,
        }
    }
}

/// Real-time safe, multi-channel linked post-mix limiter with preallocated
/// lookahead delay storage (zero allocations on the audio thread).
#[derive(Debug, Clone)]
pub struct MixLimiter {
    config: LimiterConfig,
    sample_rate_hz: u32,
    threshold_lin: f64,
    ceiling_lin: f64,
    release_coeff: f64,
    attack_coeff: f64,
    env_gain: f64,
    lookahead_frames: usize,
    write_pos: usize,
    /// Preallocated interleaved frame ring `[slot * MAX_CHANNELS + ch]`.
    delay_buf: Box<[f32]>,
    /// Preallocated per-frame linked peak ring for lookahead window scan.
    peak_ring: [f32; MAX_LOOKAHEAD_FRAMES],
}

impl MixLimiter {
    /// Allocates delay storage once off the audio thread.
    pub fn new(sample_rate_hz: u32, config: LimiterConfig) -> Self {
        let mut limiter = Self {
            config,
            sample_rate_hz: sample_rate_hz.max(8_000),
            threshold_lin: 0.891_250_9,
            ceiling_lin: 0.988_553_1,
            release_coeff: 0.001,
            attack_coeff: 0.1,
            env_gain: 1.0,
            lookahead_frames: 0,
            write_pos: 0,
            delay_buf: vec![0.0_f32; MAX_LOOKAHEAD_FRAMES * MAX_CHANNELS].into_boxed_slice(),
            peak_ring: [0.0_f32; MAX_LOOKAHEAD_FRAMES],
        };
        limiter.reconfigure(sample_rate_hz, config);
        limiter
    }

    /// Updates sample rate and limiter parameters without allocating.
    pub fn reconfigure(&mut self, sample_rate_hz: u32, config: LimiterConfig) {
        self.sample_rate_hz = sample_rate_hz.max(8_000);
        self.config = config;

        let safe_ceiling_db = if config.ceiling_db.is_finite() {
            f64::from(config.ceiling_db.clamp(-6.0, -0.05))
        } else {
            -0.1
        };
        let safe_threshold_db = if config.threshold_db.is_finite() {
            f64::from(config.threshold_db.clamp(-12.0, (safe_ceiling_db as f32) - 0.1))
        } else {
            (safe_ceiling_db - 0.9).max(-12.0)
        };

        self.threshold_lin = db_to_linear_f64(safe_threshold_db);
        self.ceiling_lin = db_to_linear_f64(safe_ceiling_db);

        let release_s = if config.release_ms.is_finite() {
            f64::from(config.release_ms.clamp(5.0, 500.0)) / 1000.0
        } else {
            0.060
        };
        self.release_coeff = 1.0 - (-1.0 / (f64::from(self.sample_rate_hz) * release_s)).exp();

        let prev_lookahead = self.lookahead_frames;
        self.lookahead_frames = match config.mode {
            LimiterMode::SoftZeroLatency => 0,
            LimiterMode::Lookahead { frames } => frames.clamp(1, MAX_LOOKAHEAD_FRAMES),
        };
        self.attack_coeff = if self.lookahead_frames > 0 {
            1.0 - (-3.0 / (self.lookahead_frames as f64)).exp()
        } else {
            1.0
        };

        if prev_lookahead != self.lookahead_frames {
            self.flush();
        }
    }

    /// Clears delay buffers and resets gain reduction to unity (`1.0`). Zero allocations.
    pub fn flush(&mut self) {
        self.env_gain = 1.0;
        self.write_pos = 0;
        for sample in self.delay_buf.iter_mut() {
            *sample = 0.0;
        }
        for peak in self.peak_ring.iter_mut() {
            *peak = 0.0;
        }
    }

    /// Reported algorithmic latency in frames (`0` for `SoftZeroLatency`).
    #[inline]
    pub fn latency_frames(&self) -> usize {
        if self.config.enabled {
            self.lookahead_frames
        } else {
            0
        }
    }

    /// Current linked gain reduction scalar in `(0.0, 1.0]`.
    #[inline]
    pub fn current_gain(&self) -> f32 {
        self.env_gain as f32
    }

    /// Processes planar audio in-place with linked multi-channel gain reduction.
    ///
    /// Returns the number of non-finite input samples sanitized to `0.0`.
    /// Strictly zero allocations, zero locks, zero panics.
    pub fn process_planar(&mut self, planes: &mut [&mut [f32]], num_frames: usize) -> u64 {
        if !self.config.enabled || planes.is_empty() || num_frames == 0 {
            return 0;
        }

        if self.lookahead_frames == 0 {
            self.process_zero_latency(planes, num_frames)
        } else {
            self.process_lookahead(planes, num_frames)
        }
    }

    /// C1-smooth soft-ceiling transfer function:
    /// - `peak <= T`: returns `1.0` (exact unity, zero distortion)
    /// - `peak > T`: maps `peak` smoothly to `T + (C - T) * tanh((peak - T) / (C - T)) < C`
    ///   and returns `mapped / peak`.
    #[inline]
    fn target_gain_for_peak(&self, peak: f64) -> f64 {
        if !peak.is_finite() || peak <= self.threshold_lin {
            return 1.0;
        }
        let headroom = (self.ceiling_lin - self.threshold_lin).max(1e-6);
        let excess = peak - self.threshold_lin;
        let shaped = self.threshold_lin + headroom * (excess / headroom).tanh();
        (shaped / peak).clamp(0.0, 1.0)
    }

    fn process_zero_latency(&mut self, planes: &mut [&mut [f32]], num_frames: usize) -> u64 {
        let mut sanitized = 0_u64;
        for frame_idx in 0..num_frames {
            let mut frame_peak = 0.0_f64;
            for plane in planes.iter() {
                if let Some(&raw) = plane.get(frame_idx) {
                    let (clean, was_bad) = sanitize_sample(raw);
                    if was_bad {
                        sanitized += 1;
                    }
                    let abs_val = f64::from(clean.abs());
                    if abs_val > frame_peak {
                        frame_peak = abs_val;
                    }
                }
            }

            let target = self.target_gain_for_peak(frame_peak);
            if target < self.env_gain {
                // Instantaneous linked peak catch prevents overshoot on zero-latency mode.
                self.env_gain = target;
            } else {
                self.env_gain += (target - self.env_gain) * self.release_coeff;
                if (1.0 - self.env_gain).abs() < 1e-9 && target >= 1.0 {
                    self.env_gain = 1.0;
                }
            }

            let g = self.env_gain as f32;
            debug_assert!(g.is_finite() && (0.0..=1.0).contains(&g));

            if g < 1.0 {
                for plane in planes.iter_mut() {
                    if let Some(sample) = plane.get_mut(frame_idx) {
                        let (clean, _) = sanitize_sample(*sample);
                        let limited = flush_denormal(clean * g);
                        debug_assert!(limited.is_finite());
                        *sample = limited;
                    }
                }
            } else {
                // Unity fast path: sanitize bad samples without modifying clean audio.
                for plane in planes.iter_mut() {
                    if let Some(sample) = plane.get_mut(frame_idx) {
                        let (clean, _) = sanitize_sample(*sample);
                        *sample = clean;
                    }
                }
            }
        }
        sanitized
    }

    fn process_lookahead(&mut self, planes: &mut [&mut [f32]], num_frames: usize) -> u64 {
        let mut sanitized = 0_u64;
        let la = self.lookahead_frames;
        let ch_count = planes.len().min(MAX_CHANNELS);

        for frame_idx in 0..num_frames {
            let mut in_peak = 0.0_f32;
            let mut delayed_peak = 0.0_f64;
            let base = self.write_pos * MAX_CHANNELS;

            for (ch, plane) in planes.iter().take(ch_count).enumerate() {
                if let Some(&raw) = plane.get(frame_idx) {
                    let (clean, was_bad) = sanitize_sample(raw);
                    if was_bad {
                        sanitized += 1;
                    }
                    let abs_val = clean.abs();
                    if abs_val > in_peak {
                        in_peak = abs_val;
                    }
                }
                if let Some(&delayed) = self.delay_buf.get(base + ch) {
                    let d_abs = f64::from(delayed.abs());
                    if d_abs > delayed_peak {
                        delayed_peak = d_abs;
                    }
                }
            }

            if let Some(slot) = self.peak_ring.get_mut(self.write_pos) {
                *slot = in_peak;
            }

            let mut window_peak = 0.0_f64;
            for &p in self.peak_ring.iter().take(la) {
                let pf = f64::from(p);
                if pf > window_peak {
                    window_peak = pf;
                }
            }

            let target = self.target_gain_for_peak(window_peak);
            if target < self.env_gain {
                self.env_gain += (target - self.env_gain) * self.attack_coeff;
            } else {
                self.env_gain += (target - self.env_gain) * self.release_coeff;
                if (1.0 - self.env_gain).abs() < 1e-9 && target >= 1.0 {
                    self.env_gain = 1.0;
                }
            }

            // Guarantee delayed output never exceeds ceiling even if attack hasn't finished.
            let safety_gain = self.target_gain_for_peak(delayed_peak);
            let effective_gain = self.env_gain.min(safety_gain) as f32;
            debug_assert!(effective_gain.is_finite() && (0.0..=1.0).contains(&effective_gain));

            for (ch, plane) in planes.iter_mut().take(ch_count).enumerate() {
                if let Some(sample) = plane.get_mut(frame_idx) {
                    let (clean_in, _) = sanitize_sample(*sample);
                    let delayed = self.delay_buf.get(base + ch).copied().unwrap_or(0.0);
                    if let Some(delay_cell) = self.delay_buf.get_mut(base + ch) {
                        *delay_cell = clean_in;
                    }
                    let out = if effective_gain < 1.0 {
                        flush_denormal(delayed * effective_gain)
                    } else {
                        flush_denormal(delayed)
                    };
                    debug_assert!(out.is_finite());
                    *sample = out;
                }
            }

            self.write_pos += 1;
            if self.write_pos >= la {
                self.write_pos = 0;
            }
        }

        sanitized
    }
}
