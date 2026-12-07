//! Allocation-free stereo Room / Hall algorithmic reverb (Schroeder/Freeverb topology).
//!
//! Uses 4 parallel low-pass-damped comb filters and 2 series all-pass diffusers per channel.
//! Delay memory is allocated ONLY inside `new()` and `set_sample_rate()`; per-frame
//! audio processing performs zero heap allocations, zero locks, and zero panics.

use serde::{Deserialize, Serialize};

use crate::biquad::flush_denormal;

pub const DEFAULT_REVERB_MIX: f32 = 0.22;
pub const MAX_REVERB_MIX: f32 = 0.65;
pub const DEFAULT_REVERB_ROOM_SIZE: f32 = 0.55;
pub const DEFAULT_REVERB_DAMPING: f32 = 0.45;

// Prime-spaced Freeverb-inspired comb & all-pass delay lengths at 44.1 kHz.
const COMB_TUNINGS_44K: [usize; 4] = [1116, 1277, 1422, 1617];
const ALLPASS_TUNINGS_44K: [usize; 2] = [556, 341];
const STEREO_SPREAD_44K: usize = 23;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
#[repr(u8)]
pub enum ReverbMode {
    #[default]
    Off = 0,
    Room = 1,
    Hall = 2,
}

impl ReverbMode {
    #[inline]
    pub fn from_u8(v: u8) -> Self {
        match v {
            1 => Self::Room,
            2 => Self::Hall,
            _ => Self::Off,
        }
    }
}

#[derive(Debug, Clone)]
struct DampedComb {
    buf: Vec<f64>,
    idx: usize,
    filter_store: f64,
}

impl DampedComb {
    fn new(len: usize) -> Self {
        Self {
            buf: vec![0.0; len.max(8)],
            idx: 0,
            filter_store: 0.0,
        }
    }

    fn resize(&mut self, len: usize) {
        self.buf.clear();
        self.buf.resize(len.max(8), 0.0);
        self.idx = 0;
        self.filter_store = 0.0;
    }

    fn reset(&mut self) {
        for s in &mut self.buf {
            *s = 0.0;
        }
        self.idx = 0;
        self.filter_store = 0.0;
    }

    #[inline]
    fn process(&mut self, input: f64, feedback: f64, damp1: f64, damp2: f64) -> f64 {
        let len = self.buf.len();
        if len == 0 {
            return 0.0;
        }
        let output = self.buf[self.idx];
        self.filter_store = flush_denormal(output * damp2 + self.filter_store * damp1);
        self.buf[self.idx] = flush_denormal(input + self.filter_store * feedback);
        self.idx += 1;
        if self.idx >= len {
            self.idx = 0;
        }
        output
    }
}

#[derive(Debug, Clone)]
struct AllPassDiffuser {
    buf: Vec<f64>,
    idx: usize,
}

impl AllPassDiffuser {
    fn new(len: usize) -> Self {
        Self {
            buf: vec![0.0; len.max(8)],
            idx: 0,
        }
    }

    fn resize(&mut self, len: usize) {
        self.buf.clear();
        self.buf.resize(len.max(8), 0.0);
        self.idx = 0;
    }

    fn reset(&mut self) {
        for s in &mut self.buf {
            *s = 0.0;
        }
        self.idx = 0;
    }

    #[inline]
    fn process(&mut self, input: f64) -> f64 {
        let len = self.buf.len();
        if len == 0 {
            return input;
        }
        let buf_out = self.buf[self.idx];
        let out = flush_denormal(-input + buf_out);
        self.buf[self.idx] = flush_denormal(input + buf_out * 0.5);
        self.idx += 1;
        if self.idx >= len {
            self.idx = 0;
        }
        out
    }
}

#[derive(Debug, Clone)]
pub struct StereoReverb {
    mode: ReverbMode,
    mix: f64,
    feedback: f64,
    damp1: f64,
    damp2: f64,
    combs_l: [DampedComb; 4],
    combs_r: [DampedComb; 4],
    allpasses_l: [AllPassDiffuser; 2],
    allpasses_r: [AllPassDiffuser; 2],
}

impl StereoReverb {
    pub fn new(sample_rate_hz: u32) -> Self {
        let sr = sample_rate_hz.max(8_000);
        let scale = f64::from(sr) / 44_100.0;
        let spread = ((STEREO_SPREAD_44K as f64) * scale).round().max(1.0) as usize;

        let combs_l = std::array::from_fn(|i| {
            DampedComb::new(((COMB_TUNINGS_44K[i] as f64) * scale).round() as usize)
        });
        let combs_r = std::array::from_fn(|i| {
            DampedComb::new(((COMB_TUNINGS_44K[i] as f64) * scale).round() as usize + spread)
        });
        let allpasses_l = std::array::from_fn(|i| {
            AllPassDiffuser::new(((ALLPASS_TUNINGS_44K[i] as f64) * scale).round() as usize)
        });
        let allpasses_r = std::array::from_fn(|i| {
            AllPassDiffuser::new(
                ((ALLPASS_TUNINGS_44K[i] as f64) * scale).round() as usize + spread,
            )
        });

        Self {
            mode: ReverbMode::Off,
            mix: 0.0,
            feedback: 0.72,
            damp1: 0.45,
            damp2: 0.55,
            combs_l,
            combs_r,
            allpasses_l,
            allpasses_r,
        }
    }

    pub fn set_sample_rate(&mut self, sample_rate_hz: u32) {
        let sr = sample_rate_hz.max(8_000);
        let scale = f64::from(sr) / 44_100.0;
        let spread = ((STEREO_SPREAD_44K as f64) * scale).round().max(1.0) as usize;

        for i in 0..4 {
            let len_l = ((COMB_TUNINGS_44K[i] as f64) * scale).round() as usize;
            self.combs_l[i].resize(len_l);
            self.combs_r[i].resize(len_l + spread);
        }
        for i in 0..2 {
            let len_l = ((ALLPASS_TUNINGS_44K[i] as f64) * scale).round() as usize;
            self.allpasses_l[i].resize(len_l);
            self.allpasses_r[i].resize(len_l + spread);
        }
    }

    pub fn configure(&mut self, mode: ReverbMode, mix: f32, room_size: f32, damping: f32) {
        self.mode = mode;
        let clean_mix = if mix.is_finite() {
            f64::from(mix.clamp(0.0, MAX_REVERB_MIX))
        } else {
            0.0
        };
        let clean_room = if room_size.is_finite() {
            f64::from(room_size.clamp(0.15, 0.92))
        } else {
            f64::from(DEFAULT_REVERB_ROOM_SIZE)
        };
        let clean_damp = if damping.is_finite() {
            f64::from(damping.clamp(0.05, 0.90))
        } else {
            f64::from(DEFAULT_REVERB_DAMPING)
        };

        self.mix = match mode {
            ReverbMode::Off => 0.0,
            ReverbMode::Room | ReverbMode::Hall => clean_mix,
        };

        // Room vs Hall acoustic scaling: Hall increases feedback decay and keeps brighter tail.
        let (room_scaled, damp_scaled) = match mode {
            ReverbMode::Off => (0.5, 0.5),
            ReverbMode::Room => (0.62 + clean_room * 0.24, (clean_damp * 0.85).clamp(0.08, 0.85)),
            ReverbMode::Hall => (0.74 + clean_room * 0.19, (clean_damp * 0.58).clamp(0.05, 0.72)),
        };

        self.feedback = room_scaled.clamp(0.45, 0.93);
        self.damp1 = damp_scaled;
        self.damp2 = 1.0 - damp_scaled;
    }

    pub fn reset(&mut self) {
        for c in &mut self.combs_l {
            c.reset();
        }
        for c in &mut self.combs_r {
            c.reset();
        }
        for a in &mut self.allpasses_l {
            a.reset();
        }
        for a in &mut self.allpasses_r {
            a.reset();
        }
    }

    #[inline]
    pub fn is_active(&self) -> bool {
        self.mode != ReverbMode::Off && self.mix > 1e-4
    }

    #[inline]
    pub fn process_stereo(&mut self, in_l: f64, in_r: f64) -> (f64, f64) {
        if !self.is_active() {
            return (in_l, in_r);
        }
        // Subtle input gain scaling prevents comb sum saturation while preserving headroom.
        let feed = (in_l + in_r) * 0.14;
        let mut acc_l = 0.0;
        let mut acc_r = 0.0;
        for i in 0..4 {
            acc_l += self.combs_l[i].process(feed, self.feedback, self.damp1, self.damp2);
            acc_r += self.combs_r[i].process(feed, self.feedback, self.damp1, self.damp2);
        }
        for i in 0..2 {
            acc_l = self.allpasses_l[i].process(acc_l);
            acc_r = self.allpasses_r[i].process(acc_r);
        }
        let dry_gain = 1.0 - self.mix * 0.45;
        let out_l = flush_denormal(in_l * dry_gain + acc_l * self.mix);
        let out_r = flush_denormal(in_r * dry_gain + acc_r * self.mix);
        (out_l, out_r)
    }

    #[inline]
    pub fn process_mono(&mut self, input: f64) -> f64 {
        if !self.is_active() {
            return input;
        }
        let (l, r) = self.process_stereo(input, input);
        0.5 * (l + r)
    }
}
