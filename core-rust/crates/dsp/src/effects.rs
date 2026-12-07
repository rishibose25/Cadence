//! Stereo Widener (with bass-mono preservation), L/R Balance, and Tier 2 effects:
//! - Podcast Voice Clarity (85 Hz rumble HPF, 260 Hz de-mud, 3 kHz vocal presence, upward leveling)
//! - Headphone Crossfeed (Bauer/Linkwitz-style ~700 Hz LPF + ~0.26 ms contralateral delay)
//! - Loudness Enhancer (program-dependent makeup boost + gentle soft saturation into final limiter)
//!
//! All stages are allocation-free and lock-free during audio processing.

use std::f64::consts::{PI, TAU};

use crate::biquad::{flush_denormal, BiquadCoeffs, EqFilterKind, SmoothedBiquad};
use crate::limiter::db_to_linear;

pub const MIN_STEREO_WIDTH: f32 = 0.0;
pub const MAX_STEREO_WIDTH: f32 = 2.0;
pub const DEFAULT_STEREO_WIDTH: f32 = 1.0;

pub const MIN_BALANCE: f32 = -1.0;
pub const MAX_BALANCE: f32 = 1.0;
pub const DEFAULT_BALANCE: f32 = 0.0;

pub const MAX_LOUDNESS_ENHANCER_DB: f32 = 12.0;
pub const DEFAULT_LOUDNESS_ENHANCER_DB: f32 = 4.0;
pub const DEFAULT_VOICE_CLARITY_AMOUNT: f32 = 0.60;
pub const DEFAULT_CROSSFEED_AMOUNT: f32 = 0.45;

/// Mid/Side stereo widener with ~120 Hz side high-pass (keeps sub-bass centered & mono-safe)
/// plus smooth L/R balance control.
#[derive(Debug, Clone)]
pub struct StereoWidthBalance {
    width: f64,
    balance: f64,
    bass_mono_alpha: f64,
    side_lp_state: f64,
}

impl StereoWidthBalance {
    pub fn new(sample_rate_hz: u32) -> Self {
        Self {
            width: 1.0,
            balance: 0.0,
            bass_mono_alpha: one_pole_alpha(sample_rate_hz, 120.0),
            side_lp_state: 0.0,
        }
    }

    pub fn set_sample_rate(&mut self, sample_rate_hz: u32) {
        self.bass_mono_alpha = one_pole_alpha(sample_rate_hz, 120.0);
        self.reset();
    }

    pub fn configure(&mut self, width: f32, balance: f32) {
        self.width = if width.is_finite() {
            f64::from(width.clamp(MIN_STEREO_WIDTH, MAX_STEREO_WIDTH))
        } else {
            1.0
        };
        self.balance = if balance.is_finite() {
            f64::from(balance.clamp(MIN_BALANCE, MAX_BALANCE))
        } else {
            0.0
        };
    }

    pub fn reset(&mut self) {
        self.side_lp_state = 0.0;
    }

    #[inline]
    pub fn is_active(&self) -> bool {
        (self.width - 1.0).abs() > 1e-4 || self.balance.abs() > 1e-4
    }

    #[inline]
    pub fn process_stereo(&mut self, in_l: f64, in_r: f64) -> (f64, f64) {
        let (mut l, mut r) = (in_l, in_r);

        if (self.width - 1.0).abs() > 1e-4 {
            let mid = 0.5 * (l + r);
            let side = 0.5 * (l - r);
            // Separate low-frequency side (< 120 Hz) so widening never destabilizes sub-bass.
            self.side_lp_state =
                flush_denormal(self.side_lp_state + self.bass_mono_alpha * (side - self.side_lp_state));
            let side_low = self.side_lp_state;
            let side_high = side - side_low;
            let bass_width = self.width.min(1.0);
            let scaled_side = side_low * bass_width + side_high * self.width;
            l = mid + scaled_side;
            r = mid - scaled_side;
        }

        if self.balance.abs() > 1e-4 {
            // Smooth balance: -1.0 attenuates R to 0 while keeping L at unity; +1.0 attenuates L.
            let gain_l = if self.balance > 0.0 {
                (1.0 - self.balance).clamp(0.0, 1.0)
            } else {
                1.0
            };
            let gain_r = if self.balance < 0.0 {
                (1.0 + self.balance).clamp(0.0, 1.0)
            } else {
                1.0
            };
            l *= gain_l;
            r *= gain_r;
        }

        (flush_denormal(l), flush_denormal(r))
    }
}

/// Tier 2 Podcast Voice Clarity processor:
/// - 85 Hz 2nd-order high-pass rumble cut
/// - 260 Hz gentle de-mud cut
/// - 3.0 kHz vocal presence lift
/// - Gentle speech leveling (upward compression for quiet voices)
#[derive(Debug, Clone)]
pub struct VoiceClarityProcessor {
    sample_rate_hz: u32,
    enabled: bool,
    amount: f64,
    hpf: SmoothedBiquad,
    demud: SmoothedBiquad,
    presence: SmoothedBiquad,
    env: f64,
    attack_coeff: f64,
    release_coeff: f64,
}

impl VoiceClarityProcessor {
    pub fn new(sample_rate_hz: u32) -> Self {
        let sr = sample_rate_hz.max(8_000);
        let mut proc = Self {
            sample_rate_hz: sr,
            enabled: false,
            amount: f64::from(DEFAULT_VOICE_CLARITY_AMOUNT),
            hpf: SmoothedBiquad::new(),
            demud: SmoothedBiquad::new(),
            presence: SmoothedBiquad::new(),
            env: 0.0,
            attack_coeff: time_coeff(sr, 8.0),
            release_coeff: time_coeff(sr, 95.0),
        };
        proc.update_filters(true);
        proc
    }

    pub fn set_sample_rate(&mut self, sample_rate_hz: u32) {
        let sr = sample_rate_hz.max(8_000);
        self.sample_rate_hz = sr;
        self.attack_coeff = time_coeff(sr, 8.0);
        self.release_coeff = time_coeff(sr, 95.0);
        self.update_filters(true);
        self.reset();
    }

    pub fn configure(&mut self, enabled: bool, amount: f32) {
        self.enabled = enabled;
        self.amount = if amount.is_finite() {
            f64::from(amount.clamp(0.0, 1.0))
        } else {
            f64::from(DEFAULT_VOICE_CLARITY_AMOUNT)
        };
        self.update_filters(false);
    }

    pub fn reset(&mut self) {
        self.hpf.reset_state();
        self.demud.reset_state();
        self.presence.reset_state();
        self.env = 0.0;
    }

    #[inline]
    pub fn is_active(&self) -> bool {
        self.enabled && self.amount > 1e-4
    }

    fn update_filters(&mut self, snap: bool) {
        let sr = f64::from(self.sample_rate_hz);
        let (hpf_c, demud_c, pres_c) = if self.is_active() {
            (
                design_highpass_85hz(sr),
                BiquadCoeffs::design(EqFilterKind::Peaking, sr, 260.0, 1.1, -2.5 * self.amount),
                BiquadCoeffs::design(EqFilterKind::Peaking, sr, 3_000.0, 1.0, 4.0 * self.amount),
            )
        } else {
            (BiquadCoeffs::unity(), BiquadCoeffs::unity(), BiquadCoeffs::unity())
        };
        if snap {
            self.hpf.snap_to(hpf_c);
            self.demud.snap_to(demud_c);
            self.presence.snap_to(pres_c);
        } else {
            let ramp = ((sr * 0.012).round() as u32).max(1);
            self.hpf.set_target(hpf_c, ramp);
            self.demud.set_target(demud_c, ramp);
            self.presence.set_target(pres_c, ramp);
        }
    }

    #[inline]
    fn leveling_gain(&mut self, level: f64) -> f64 {
        let coeff = if level > self.env {
            self.attack_coeff
        } else {
            self.release_coeff
        };
        self.env = flush_denormal(coeff * self.env + (1.0 - coeff) * level);
        // Gentle upward boost for quiet dialogue (above noise floor 0.004, below -10 dBFS ~0.31).
        if self.env < 0.004 {
            return 1.0;
        }
        let target_rms = 0.22;
        let ratio = (target_rms / self.env.max(0.015)).clamp(0.75, 2.0);
        let boost = 1.0 + (ratio - 1.0) * (0.45 * self.amount);
        boost.clamp(0.75, 1.85)
    }

    #[inline]
    pub fn process_mono(&mut self, input: f64) -> f64 {
        if !self.is_active() {
            return input;
        }
        let s = self.hpf.process_mono(input);
        let s = self.demud.process_mono(s);
        let s = self.presence.process_mono(s);
        let g = self.leveling_gain(s.abs());
        flush_denormal(s * g)
    }

    #[inline]
    pub fn process_stereo(&mut self, in_l: f64, in_r: f64) -> (f64, f64) {
        if !self.is_active() {
            return (in_l, in_r);
        }
        let (l, r) = self.hpf.process_stereo(in_l, in_r);
        let (l, r) = self.demud.process_stereo(l, r);
        let (l, r) = self.presence.process_stereo(l, r);
        let g = self.leveling_gain(l.abs().max(r.abs()));
        (flush_denormal(l * g), flush_denormal(r * g))
    }
}

/// Tier 2 Headphone Crossfeed (Bauer/Linkwitz-inspired): blends low-passed (~700 Hz) and
/// ~0.26 ms delayed contralateral audio across ears to reduce hard-panned headphone fatigue.
#[derive(Debug, Clone)]
pub struct CrossfeedProcessor {
    sample_rate_hz: u32,
    enabled: bool,
    amount: f64,
    delay_samples: usize,
    lp_alpha: f64,
    lp_l: f64,
    lp_r: f64,
    buf_l: Vec<f64>,
    buf_r: Vec<f64>,
    write_idx: usize,
}

impl CrossfeedProcessor {
    pub fn new(sample_rate_hz: u32) -> Self {
        let sr = sample_rate_hz.max(8_000);
        let delay = crossfeed_delay_samples(sr);
        let cap = (delay + 4).max(8);
        Self {
            sample_rate_hz: sr,
            enabled: false,
            amount: f64::from(DEFAULT_CROSSFEED_AMOUNT),
            delay_samples: delay,
            lp_alpha: one_pole_alpha(sr, 700.0),
            lp_l: 0.0,
            lp_r: 0.0,
            buf_l: vec![0.0; cap],
            buf_r: vec![0.0; cap],
            write_idx: 0,
        }
    }

    pub fn set_sample_rate(&mut self, sample_rate_hz: u32) {
        let sr = sample_rate_hz.max(8_000);
        self.sample_rate_hz = sr;
        let delay = crossfeed_delay_samples(sr);
        let cap = (delay + 4).max(8);
        self.delay_samples = delay;
        self.lp_alpha = one_pole_alpha(sr, 700.0);
        self.buf_l.clear();
        self.buf_l.resize(cap, 0.0);
        self.buf_r.clear();
        self.buf_r.resize(cap, 0.0);
        self.reset();
    }

    pub fn configure(&mut self, enabled: bool, amount: f32) {
        self.enabled = enabled;
        self.amount = if amount.is_finite() {
            f64::from(amount.clamp(0.0, 1.0))
        } else {
            f64::from(DEFAULT_CROSSFEED_AMOUNT)
        };
    }

    pub fn reset(&mut self) {
        for s in &mut self.buf_l {
            *s = 0.0;
        }
        for s in &mut self.buf_r {
            *s = 0.0;
        }
        self.write_idx = 0;
        self.lp_l = 0.0;
        self.lp_r = 0.0;
    }

    #[inline]
    pub fn is_active(&self) -> bool {
        self.enabled && self.amount > 1e-4
    }

    #[inline]
    pub fn process_stereo(&mut self, in_l: f64, in_r: f64) -> (f64, f64) {
        if !self.is_active() || self.buf_l.is_empty() {
            return (in_l, in_r);
        }
        let len = self.buf_l.len();
        self.buf_l[self.write_idx] = flush_denormal(in_l);
        self.buf_r[self.write_idx] = flush_denormal(in_r);

        let read_idx = (self.write_idx + len - (self.delay_samples % len)) % len;
        let del_l = self.buf_l[read_idx];
        let del_r = self.buf_r[read_idx];

        self.write_idx += 1;
        if self.write_idx >= len {
            self.write_idx = 0;
        }

        self.lp_l = flush_denormal(self.lp_l + self.lp_alpha * (del_l - self.lp_l));
        self.lp_r = flush_denormal(self.lp_r + self.lp_alpha * (del_r - self.lp_r));

        let feed = 0.30 * self.amount;
        let norm = 1.0 / (1.0 + feed);
        let out_l = flush_denormal((in_l + self.lp_r * feed) * norm);
        let out_r = flush_denormal((in_r + self.lp_l * feed) * norm);
        (out_l, out_r)
    }
}

/// Tier 2 Loudness Enhancer: smooth program-dependent makeup boost + soft saturation
/// feeding safely into the final brickwall `PeakLimiter`.
#[derive(Debug, Clone, Copy)]
pub struct LoudnessEnhancerProcessor {
    enabled: bool,
    boost_db: f64,
    max_gain_linear: f64,
    env: f64,
    attack_coeff: f64,
    release_coeff: f64,
}

impl LoudnessEnhancerProcessor {
    pub fn new(sample_rate_hz: u32) -> Self {
        let sr = sample_rate_hz.max(8_000);
        Self {
            enabled: false,
            boost_db: f64::from(DEFAULT_LOUDNESS_ENHANCER_DB),
            max_gain_linear: db_to_linear(f64::from(DEFAULT_LOUDNESS_ENHANCER_DB)),
            env: 0.0,
            attack_coeff: time_coeff(sr, 5.0),
            release_coeff: time_coeff(sr, 120.0),
        }
    }

    pub fn set_sample_rate(&mut self, sample_rate_hz: u32) {
        let sr = sample_rate_hz.max(8_000);
        self.attack_coeff = time_coeff(sr, 5.0);
        self.release_coeff = time_coeff(sr, 120.0);
        self.reset();
    }

    pub fn configure(&mut self, enabled: bool, boost_db: f32) {
        self.enabled = enabled;
        self.boost_db = if boost_db.is_finite() {
            f64::from(boost_db.clamp(0.0, MAX_LOUDNESS_ENHANCER_DB))
        } else {
            0.0
        };
        self.max_gain_linear = db_to_linear(self.boost_db);
    }

    pub fn reset(&mut self) {
        self.env = 0.0;
    }

    #[inline]
    pub fn is_active(&self) -> bool {
        self.enabled && self.boost_db > 0.05
    }

    #[inline]
    fn compute_gain(&mut self, peak: f64) -> f64 {
        let coeff = if peak > self.env {
            self.attack_coeff
        } else {
            self.release_coeff
        };
        self.env = flush_denormal(coeff * self.env + (1.0 - coeff) * peak);
        // Scale boost gracefully downward as input approaches full scale to reduce pumping.
        let headroom_ratio = (1.0 - self.env * 0.65).clamp(0.35, 1.0);
        1.0 + (self.max_gain_linear - 1.0) * headroom_ratio
    }

    #[inline]
    fn soft_shape(x: f64) -> f64 {
        let ax = x.abs();
        if ax <= 0.85 {
            x
        } else {
            x.signum() * (0.85 + 0.15 * ((ax - 0.85) / 0.15).tanh())
        }
    }

    #[inline]
    pub fn process_mono(&mut self, input: f64) -> f64 {
        if !self.is_active() {
            return input;
        }
        let g = self.compute_gain(input.abs());
        flush_denormal(Self::soft_shape(input * g))
    }

    #[inline]
    pub fn process_stereo(&mut self, in_l: f64, in_r: f64) -> (f64, f64) {
        if !self.is_active() {
            return (in_l, in_r);
        }
        let g = self.compute_gain(in_l.abs().max(in_r.abs()));
        (
            flush_denormal(Self::soft_shape(in_l * g)),
            flush_denormal(Self::soft_shape(in_r * g)),
        )
    }
}

fn design_highpass_85hz(sample_rate_hz: f64) -> BiquadCoeffs {
    if sample_rate_hz < 8_000.0 {
        return BiquadCoeffs::unity();
    }
    let w0 = TAU * 85.0 / sample_rate_hz;
    let cos_w0 = w0.cos();
    let alpha = w0.sin() / (2.0 * std::f64::consts::FRAC_1_SQRT_2);
    let a0 = 1.0 + alpha;
    if a0.abs() < 1e-15 {
        return BiquadCoeffs::unity();
    }
    let c = BiquadCoeffs {
        b0: ((1.0 + cos_w0) * 0.5) / a0,
        b1: -(1.0 + cos_w0) / a0,
        b2: ((1.0 + cos_w0) * 0.5) / a0,
        a1: (-2.0 * cos_w0) / a0,
        a2: (1.0 - alpha) / a0,
    };
    if c.is_stable() {
        c
    } else {
        BiquadCoeffs::unity()
    }
}

fn crossfeed_delay_samples(sample_rate_hz: u32) -> usize {
    ((f64::from(sample_rate_hz) * 0.00026).round() as usize).max(1)
}

fn one_pole_alpha(sample_rate_hz: u32, cutoff_hz: f64) -> f64 {
    let w = (TAU * cutoff_hz / f64::from(sample_rate_hz.max(8_000))).min(PI * 0.9);
    (1.0 - (-w).exp()).clamp(0.001, 1.0)
}

fn time_coeff(sample_rate_hz: u32, ms: f64) -> f64 {
    let frames = (f64::from(sample_rate_hz.max(8_000)) * ms / 1000.0).max(1.0);
    (-1.0 / frames).exp()
}
