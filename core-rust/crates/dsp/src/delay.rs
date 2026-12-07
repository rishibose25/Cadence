//! Allocation-free stereo / ping-pong delay effect with damped feedback loop.
//!
//! Delay buffers are pre-allocated up to `MAX_DELAY_MS` ONLY inside `new()` and
//! `set_sample_rate()`. Real-time audio processing performs zero heap allocations.

use std::f64::consts::TAU;

use crate::biquad::flush_denormal;

pub const MIN_DELAY_TIME_MS: f32 = 40.0;
pub const MAX_DELAY_TIME_MS: f32 = 600.0;
pub const DEFAULT_DELAY_TIME_MS: f32 = 240.0;
pub const MAX_DELAY_FEEDBACK: f32 = 0.65;
pub const DEFAULT_DELAY_FEEDBACK: f32 = 0.30;
pub const MAX_DELAY_MIX: f32 = 0.50;
pub const DEFAULT_DELAY_MIX: f32 = 0.20;

#[derive(Debug, Clone)]
pub struct StereoDelay {
    sample_rate_hz: u32,
    enabled: bool,
    delay_samples: usize,
    feedback: f64,
    mix: f64,
    ping_pong: bool,
    damp_alpha: f64,
    damp_l: f64,
    damp_r: f64,
    buf_l: Vec<f64>,
    buf_r: Vec<f64>,
    write_idx: usize,
}

impl StereoDelay {
    pub fn new(sample_rate_hz: u32) -> Self {
        let sr = sample_rate_hz.max(8_000);
        let cap = max_buffer_len(sr);
        let default_samples = ms_to_samples(sr, f64::from(DEFAULT_DELAY_TIME_MS)).min(cap - 1);
        Self {
            sample_rate_hz: sr,
            enabled: false,
            delay_samples: default_samples,
            feedback: f64::from(DEFAULT_DELAY_FEEDBACK),
            mix: f64::from(DEFAULT_DELAY_MIX),
            ping_pong: true,
            damp_alpha: compute_damp_alpha(sr, 4_500.0),
            damp_l: 0.0,
            damp_r: 0.0,
            buf_l: vec![0.0; cap],
            buf_r: vec![0.0; cap],
            write_idx: 0,
        }
    }

    pub fn set_sample_rate(&mut self, sample_rate_hz: u32) {
        let sr = sample_rate_hz.max(8_000);
        self.sample_rate_hz = sr;
        let cap = max_buffer_len(sr);
        self.buf_l.clear();
        self.buf_l.resize(cap, 0.0);
        self.buf_r.clear();
        self.buf_r.resize(cap, 0.0);
        self.write_idx = 0;
        self.damp_l = 0.0;
        self.damp_r = 0.0;
        self.damp_alpha = compute_damp_alpha(sr, 4_500.0);
        self.delay_samples = self.delay_samples.clamp(1, cap.saturating_sub(1).max(1));
    }

    pub fn configure(
        &mut self,
        enabled: bool,
        delay_time_ms: f32,
        feedback: f32,
        mix: f32,
        ping_pong: bool,
    ) {
        self.enabled = enabled;
        let ms = if delay_time_ms.is_finite() {
            f64::from(delay_time_ms.clamp(MIN_DELAY_TIME_MS, MAX_DELAY_TIME_MS))
        } else {
            f64::from(DEFAULT_DELAY_TIME_MS)
        };
        let max_idx = self.buf_l.len().saturating_sub(1).max(1);
        self.delay_samples = ms_to_samples(self.sample_rate_hz, ms).clamp(1, max_idx);
        self.feedback = if feedback.is_finite() {
            f64::from(feedback.clamp(0.0, MAX_DELAY_FEEDBACK))
        } else {
            f64::from(DEFAULT_DELAY_FEEDBACK)
        };
        self.mix = if mix.is_finite() {
            f64::from(mix.clamp(0.0, MAX_DELAY_MIX))
        } else {
            f64::from(DEFAULT_DELAY_MIX)
        };
        self.ping_pong = ping_pong;
    }

    pub fn reset(&mut self) {
        for s in &mut self.buf_l {
            *s = 0.0;
        }
        for s in &mut self.buf_r {
            *s = 0.0;
        }
        self.write_idx = 0;
        self.damp_l = 0.0;
        self.damp_r = 0.0;
    }

    #[inline]
    pub fn is_active(&self) -> bool {
        self.enabled && self.mix > 1e-4
    }

    #[inline]
    pub fn process_stereo(&mut self, in_l: f64, in_r: f64) -> (f64, f64) {
        if !self.is_active() || self.buf_l.is_empty() {
            return (in_l, in_r);
        }
        let len = self.buf_l.len();
        let read_idx = (self.write_idx + len - (self.delay_samples % len)) % len;
        let tap_l = self.buf_l[read_idx];
        let tap_r = self.buf_r[read_idx];

        // Warm one-pole low-pass damping in the feedback path.
        self.damp_l = flush_denormal(self.damp_l + self.damp_alpha * (tap_l - self.damp_l));
        self.damp_r = flush_denormal(self.damp_r + self.damp_alpha * (tap_r - self.damp_r));

        if self.ping_pong {
            let mono_feed = 0.5 * (in_l + in_r);
            self.buf_l[self.write_idx] = flush_denormal(mono_feed + self.damp_r * self.feedback);
            self.buf_r[self.write_idx] = flush_denormal(self.damp_l * self.feedback);
        } else {
            self.buf_l[self.write_idx] = flush_denormal(in_l + self.damp_l * self.feedback);
            self.buf_r[self.write_idx] = flush_denormal(in_r + self.damp_r * self.feedback);
        }

        self.write_idx += 1;
        if self.write_idx >= len {
            self.write_idx = 0;
        }

        let out_l = flush_denormal(in_l + tap_l * self.mix);
        let out_r = flush_denormal(in_r + tap_r * self.mix);
        (out_l, out_r)
    }

    #[inline]
    pub fn process_mono(&mut self, input: f64) -> f64 {
        if !self.is_active() || self.buf_l.is_empty() {
            return input;
        }
        let len = self.buf_l.len();
        let read_idx = (self.write_idx + len - (self.delay_samples % len)) % len;
        let tap = self.buf_l[read_idx];
        self.damp_l = flush_denormal(self.damp_l + self.damp_alpha * (tap - self.damp_l));
        self.buf_l[self.write_idx] = flush_denormal(input + self.damp_l * self.feedback);
        self.write_idx += 1;
        if self.write_idx >= len {
            self.write_idx = 0;
        }
        flush_denormal(input + tap * self.mix)
    }
}

fn max_buffer_len(sample_rate_hz: u32) -> usize {
    ((f64::from(sample_rate_hz) * f64::from(MAX_DELAY_TIME_MS) / 1000.0).ceil() as usize + 8)
        .max(64)
}

fn ms_to_samples(sample_rate_hz: u32, ms: f64) -> usize {
    ((f64::from(sample_rate_hz) * ms) / 1000.0).round().max(1.0) as usize
}

fn compute_damp_alpha(sample_rate_hz: u32, cutoff_hz: f64) -> f64 {
    let w = (TAU * cutoff_hz / f64::from(sample_rate_hz.max(8_000))).min(std::f64::consts::PI * 0.9);
    (1.0 - (-w).exp()).clamp(0.05, 1.0)
}
