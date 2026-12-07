//! 8D Spatial Movement processor (headphones recommended).
//!
//! Models two virtual stereo sources initially positioned at ±30° azimuth (`L` at `-30°`,
//! `R` at `+30°`) orbiting smoothly around the listener's head on a 6–30 s LFO.
//! Applies physically inspired Interaural Level Difference (ILD), fractional-sample
//! Interaural Time Difference (ITD), and contralateral head-shadow low-pass filtering
//! while maintaining mono-sum compatibility and zero real-time heap allocations.

use std::f64::consts::{PI, TAU};

use serde::{Deserialize, Serialize};

use crate::biquad::flush_denormal;

/// User-facing guidance string for 8D spatial listening.
pub const SPATIAL_8D_HEADPHONES_NOTE: &str = "Headphones recommended for 8D spatial audio";

/// Minimum LFO orbit period in seconds (caps rotation speed at 1/6 Hz to prevent listener fatigue).
pub const MIN_SPATIAL_8D_PERIOD_SEC: f32 = 6.0;
/// Maximum LFO orbit period in seconds (slowest orbit: 1/30 Hz).
pub const MAX_SPATIAL_8D_PERIOD_SEC: f32 = 30.0;
/// Gentle default orbit period in seconds.
pub const DEFAULT_SPATIAL_8D_PERIOD_SEC: f32 = 14.0;
/// Gentle default depth/radius (`0.0..=1.0`).
pub const DEFAULT_SPATIAL_8D_DEPTH: f32 = 0.45;

/// Max ITD in seconds (~0.45 ms keeps binaural cues vivid while preventing destructive mono comb notches).
const MAX_ITD_SECONDS: f64 = 0.00045;
/// Initial virtual speaker azimuth offset (±30 degrees).
const VIRTUAL_SOURCE_OFFSET_RAD: f64 = PI / 6.0;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
#[repr(u8)]
pub enum Spatial8dDirection {
    #[default]
    Clockwise = 0,
    CounterClockwise = 1,
}

impl Spatial8dDirection {
    #[inline]
    pub fn from_u8(v: u8) -> Self {
        match v {
            1 => Self::CounterClockwise,
            _ => Self::Clockwise,
        }
    }

    #[inline]
    pub fn sign(self) -> f64 {
        match self {
            Self::Clockwise => 1.0,
            Self::CounterClockwise => -1.0,
        }
    }
}

/// Allocation-free fractional delay line used for smooth ITD modulation.
#[derive(Debug, Clone)]
struct FractionalDelayLine {
    buf: Vec<f64>,
    write_idx: usize,
    max_delay: usize,
}

impl FractionalDelayLine {
    fn new(sample_rate_hz: u32) -> Self {
        let max_delay = ((f64::from(sample_rate_hz) * MAX_ITD_SECONDS).ceil() as usize).max(4) + 4;
        Self {
            buf: vec![0.0; max_delay + 2],
            write_idx: 0,
            max_delay,
        }
    }

    fn set_sample_rate(&mut self, sample_rate_hz: u32) {
        let max_delay = ((f64::from(sample_rate_hz) * MAX_ITD_SECONDS).ceil() as usize).max(4) + 4;
        self.max_delay = max_delay;
        self.buf.clear();
        self.buf.resize(max_delay + 2, 0.0);
        self.write_idx = 0;
    }

    fn reset(&mut self) {
        for s in &mut self.buf {
            *s = 0.0;
        }
        self.write_idx = 0;
    }

    #[inline]
    fn push(&mut self, sample: f64) {
        let len = self.buf.len();
        if len == 0 {
            return;
        }
        self.buf[self.write_idx] = flush_denormal(sample);
        self.write_idx += 1;
        if self.write_idx >= len {
            self.write_idx = 0;
        }
    }

    #[inline]
    fn read_fractional(&self, delay_samples: f64) -> f64 {
        let len = self.buf.len();
        if len < 2 {
            return 0.0;
        }
        let clamped = delay_samples.clamp(0.0, (self.max_delay as f64).min((len - 2) as f64));
        let idx_int = clamped.floor() as usize;
        let frac = clamped - idx_int as f64;

        // `write_idx` points to the next slot to write; most recent sample is at `write_idx - 1`.
        let newest = if self.write_idx == 0 {
            len - 1
        } else {
            self.write_idx - 1
        };
        let pos0 = (newest + len - (idx_int % len)) % len;
        let pos1 = if pos0 == 0 { len - 1 } else { pos0 - 1 };
        let s0 = self.buf[pos0];
        let s1 = self.buf[pos1];
        flush_denormal(s0 + (s1 - s0) * frac)
    }
}

/// One-pole low-pass filter modeling frequency-dependent contralateral head shadow.
#[derive(Debug, Clone, Copy, Default)]
struct HeadShadowFilter {
    state: f64,
}

impl HeadShadowFilter {
    #[inline]
    fn reset(&mut self) {
        self.state = 0.0;
    }

    #[inline]
    fn process(&mut self, input: f64, alpha: f64) -> f64 {
        let y = self.state + alpha * (input - self.state);
        self.state = flush_denormal(y);
        self.state
    }
}

/// Per-player 8D Spatial Movement processor with two orbiting virtual sources (±30°).
#[derive(Debug, Clone)]
pub struct Spatial8dProcessor {
    sample_rate_hz: u32,
    enabled: bool,
    period_sec: f64,
    depth: f64,
    direction: Spatial8dDirection,
    lfo_phase_rad: f64,
    // Separate delay lines for virtual source L and virtual source R
    src_l_delay: FractionalDelayLine,
    src_r_delay: FractionalDelayLine,
    // Four ear-source head-shadow filters (srcL->earL, srcL->earR, srcR->earL, srcR->earR)
    shadow_ll: HeadShadowFilter,
    shadow_lr: HeadShadowFilter,
    shadow_rl: HeadShadowFilter,
    shadow_rr: HeadShadowFilter,
}

impl Spatial8dProcessor {
    pub fn new(sample_rate_hz: u32) -> Self {
        let sr = sample_rate_hz.max(8_000);
        Self {
            sample_rate_hz: sr,
            enabled: false,
            period_sec: f64::from(DEFAULT_SPATIAL_8D_PERIOD_SEC),
            depth: f64::from(DEFAULT_SPATIAL_8D_DEPTH),
            direction: Spatial8dDirection::Clockwise,
            lfo_phase_rad: 0.0,
            src_l_delay: FractionalDelayLine::new(sr),
            src_r_delay: FractionalDelayLine::new(sr),
            shadow_ll: HeadShadowFilter::default(),
            shadow_lr: HeadShadowFilter::default(),
            shadow_rl: HeadShadowFilter::default(),
            shadow_rr: HeadShadowFilter::default(),
        }
    }

    pub fn set_sample_rate(&mut self, sample_rate_hz: u32) {
        let sr = sample_rate_hz.max(8_000);
        self.sample_rate_hz = sr;
        self.src_l_delay.set_sample_rate(sr);
        self.src_r_delay.set_sample_rate(sr);
        self.reset();
    }

    pub fn configure(
        &mut self,
        enabled: bool,
        period_sec: f32,
        depth: f32,
        direction: Spatial8dDirection,
    ) {
        self.enabled = enabled;
        self.period_sec = if period_sec.is_finite() {
            f64::from(period_sec.clamp(MIN_SPATIAL_8D_PERIOD_SEC, MAX_SPATIAL_8D_PERIOD_SEC))
        } else {
            f64::from(DEFAULT_SPATIAL_8D_PERIOD_SEC)
        };
        self.depth = if depth.is_finite() {
            f64::from(depth.clamp(0.0, 1.0))
        } else {
            f64::from(DEFAULT_SPATIAL_8D_DEPTH)
        };
        self.direction = direction;
    }

    pub fn reset(&mut self) {
        self.lfo_phase_rad = 0.0;
        self.src_l_delay.reset();
        self.src_r_delay.reset();
        self.shadow_ll.reset();
        self.shadow_lr.reset();
        self.shadow_rl.reset();
        self.shadow_rr.reset();
    }

    #[inline]
    pub fn is_active(&self) -> bool {
        self.enabled && self.depth > 1e-4
    }

    #[inline]
    pub fn process_stereo(&mut self, in_l: f64, in_r: f64) -> (f64, f64) {
        if !self.is_active() {
            return (in_l, in_r);
        }

        let sr = f64::from(self.sample_rate_hz);
        let phase_inc = (TAU / (self.period_sec * sr)) * self.direction.sign();
        self.lfo_phase_rad = (self.lfo_phase_rad + phase_inc).rem_euclid(TAU);

        // Push current input into fractional delay lines for ITD lookup.
        self.src_l_delay.push(in_l);
        self.src_r_delay.push(in_r);

        // Virtual source L starts at -30 deg, Virtual source R starts at +30 deg,
        // both orbiting smoothly around the listener at `lfo_phase_rad`.
        let az_l = self.lfo_phase_rad - VIRTUAL_SOURCE_OFFSET_RAD;
        let az_r = self.lfo_phase_rad + VIRTUAL_SOURCE_OFFSET_RAD;

        let (ll, lr) = self.render_virtual_source(az_l, true);
        let (rl, rr) = self.render_virtual_source(az_r, false);

        // Combine both virtual sources with energy preservation (~1/sqrt(2) scale on summed
        // dual sources so overall loudness stays closely matched to dry input).
        let spatial_l = (ll + rl) * 0.72;
        let spatial_r = (lr + rr) * 0.72;

        // Blend with a subtle phase-coherent dry anchor (15% at full depth) to guarantee
        // strong mono-sum compatibility and smooth depth control from 0.0 -> 1.0.
        let wet_mix = self.depth * 0.85;
        let dry_mix = 1.0 - wet_mix;
        let out_l = flush_denormal(in_l * dry_mix + spatial_l * wet_mix);
        let out_r = flush_denormal(in_r * dry_mix + spatial_r * wet_mix);
        (out_l, out_r)
    }

    #[inline]
    fn render_virtual_source(&mut self, azimuth_rad: f64, is_left_source: bool) -> (f64, f64) {
        // sin(az): -1.0 = hard left ear, 0.0 = center/front/back, +1.0 = hard right ear
        // cos(az): +1.0 = front, -1.0 = behind
        let lateral = azimuth_rad.sin();
        let back_factor = (-azimuth_rad.cos()).max(0.0);

        // Subtle front/back distance attenuation (recessed slightly when behind listener).
        let rear_atten = 1.0 - 0.14 * self.depth * back_factor;

        // Constant-power ILD panning law.
        let pan_angle = ((lateral * 0.85 * self.depth) + 1.0) * (PI * 0.25);
        let gain_l = pan_angle.cos() * rear_atten;
        let gain_r = pan_angle.sin() * rear_atten;

        // Physically bounded ITD (0..MAX_ITD_SECONDS) on the contralateral ear.
        let max_itd_samples = MAX_ITD_SECONDS * f64::from(self.sample_rate_hz) * self.depth;
        let itd_samples = lateral.abs() * max_itd_samples;
        let (delay_l, delay_r) = if lateral >= 0.0 {
            // Source is on right side -> left ear receives delayed signal
            (itd_samples, 0.0)
        } else {
            // Source is on left side -> right ear receives delayed signal
            (0.0, itd_samples)
        };

        let (raw_l, raw_r) = if is_left_source {
            (
                self.src_l_delay.read_fractional(delay_l),
                self.src_l_delay.read_fractional(delay_r),
            )
        } else {
            (
                self.src_r_delay.read_fractional(delay_l),
                self.src_r_delay.read_fractional(delay_r),
            )
        };

        // Contralateral & rear head-shadow low-pass cutoff modulation (2.2 kHz .. 18 kHz).
        let shadow_l_amt = (lateral.max(0.0) * 0.75 + back_factor * 0.25) * self.depth;
        let shadow_r_amt = ((-lateral).max(0.0) * 0.75 + back_factor * 0.25) * self.depth;
        let alpha_l = self.shadow_alpha(shadow_l_amt);
        let alpha_r = self.shadow_alpha(shadow_r_amt);

        let (filt_l, filt_r) = if is_left_source {
            (
                self.shadow_ll.process(raw_l, alpha_l),
                self.shadow_lr.process(raw_r, alpha_r),
            )
        } else {
            (
                self.shadow_rl.process(raw_l, alpha_l),
                self.shadow_rr.process(raw_r, alpha_r),
            )
        };

        (filt_l * gain_l, filt_r * gain_r)
    }

    #[inline]
    fn shadow_alpha(&self, shadow_amount: f64) -> f64 {
        let s = shadow_amount.clamp(0.0, 1.0);
        // Exponentially sweep cutoff from 18 kHz (unobstructed) to 2.2 kHz (deep contralateral shadow).
        let cutoff_hz = 18_000.0 * (2_200.0_f64 / 18_000.0_f64).powf(s);
        let w = (TAU * cutoff_hz / f64::from(self.sample_rate_hz)).min(PI * 0.95);
        (1.0 - (-w).exp()).clamp(0.05, 1.0)
    }
}
