//! Crossfade gain laws, exact reference evaluation, candidate real-time gain
//! evaluators (rotating phasor, interpolated LUT, per-block ramp), per-sample
//! gain smoothing, and denormal/NaN sanitization.

use std::f64::consts::FRAC_PI_2;

use crate::contracts::CurveLaw;

/// Threshold below which tiny `f32` values are flushed to `0.0` to prevent
/// subnormal/denormal CPU stalls on ARM and x86 cores.
pub const DENORMAL_THRESHOLD: f32 = 1e-24;

/// Number of intervals in [`LutGainEvaluator`].
/// `M = 2048` (`2049` entries, ~8 KB in L1 cache) gives theoretical worst-case
/// linear-interpolation error `<= ((pi/2)/2048)^2 / 8 ~= 7.35e-8`, keeping
/// `|g_out^2 + g_in^2 - 1| < 1.5e-7` (well within the `1e-6` acceptance bound).
pub const LUT_INTERVALS: usize = 2_048;
const LUT_LEN: usize = LUT_INTERVALS + 1;

/// Pair of outgoing (track A) and incoming (track B) crossfade curve gains.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct GainPair {
    pub out: f32,
    pub in_: f32,
}

/// Flushes denormal/subnormal `f32` samples to `+0.0`.
#[inline]
pub fn flush_denormal(x: f32) -> f32 {
    if x.abs() < DENORMAL_THRESHOLD {
        0.0
    } else {
        x
    }
}

/// Sanitizes untrusted external PCM samples: replaces NaN/Inf with `0.0`
/// (returning `true` in the flag so telemetry can count bad inputs) and
/// flushes denormals to `0.0`.
#[inline]
pub fn sanitize_sample(x: f32) -> (f32, bool) {
    if !x.is_finite() {
        (0.0, true)
    } else {
        (flush_denormal(x), false)
    }
}

/// Converts decibels to linear gain in `f64`, returning `1.0` for non-finite inputs.
#[inline]
pub fn db_to_linear_f64(db: f64) -> f64 {
    if !db.is_finite() {
        1.0
    } else {
        10.0_f64.powf(db / 20.0)
    }
}

/// Converts decibels to linear gain in `f32`, returning `1.0` for non-finite inputs.
#[inline]
pub fn db_to_linear_f32(db: f32) -> f32 {
    db_to_linear_f64(f64::from(db)) as f32
}

/// Reference exact `f64` evaluation of [`CurveLaw`] at progress `p in [0, 1]`.
///
/// Guarantees exact endpoints:
/// - `p <= 0.0 -> (1.0, 0.0)`
/// - `p >= 1.0 -> (0.0, 1.0)`
#[inline]
pub fn eval_curve_exact_f64(law: CurveLaw, p: f64) -> (f64, f64) {
    if !p.is_finite() || p <= 0.0 {
        return (1.0, 0.0);
    }
    if p >= 1.0 {
        return (0.0, 1.0);
    }
    match law {
        CurveLaw::EqualPower => {
            let theta = p * FRAC_PI_2;
            (theta.cos(), theta.sin())
        }
        CurveLaw::EqualGain => (1.0 - p, p),
        CurveLaw::Compromise45Db => {
            let theta = p * FRAC_PI_2;
            let c = theta.cos();
            let s = theta.sin();
            (c * c.sqrt(), s * s.sqrt())
        }
    }
}

/// **(Chosen Evaluator)** Coupled-form `f64` rotating-phasor gain evaluator.
///
/// Advances `(c, s)` by `delta = (pi/2) / (N - 1)` per frame using 4 FMAs in `f64`,
/// periodic 1st-order Newton unit-circle renormalization every 1024 frames, and
/// exact endpoint pinning at `k = 0` and `k = N - 1`.
///
/// - Error vs exact `f64` `cos`/`sin`: `< 1e-12` in `f64`, `< 1.2e-7` after cast to `f32`
///   (`|g_out^2 + g_in^2 - 1| < 2.5e-7`, strictly `< 1e-6`).
/// - Strictly block-size invariant across `1..=8192` frames.
/// - Zero heap allocation, zero lookup-table L1 cache footprint (fits in FP registers).
#[derive(Debug, Clone, Copy)]
pub struct PhasorGainEvaluator {
    law: CurveLaw,
    len_frames: u64,
    frame_idx: u64,
    inv_denom: f64,
    cos_val: f64,
    sin_val: f64,
    cos_step: f64,
    sin_step: f64,
    renorm_counter: u16,
}

impl PhasorGainEvaluator {
    const RENORM_PERIOD: u16 = 1_024;

    pub fn new(law: CurveLaw, len_frames: u64) -> Self {
        let mut eval = Self {
            law,
            len_frames: 0,
            frame_idx: 0,
            inv_denom: 0.0,
            cos_val: 1.0,
            sin_val: 0.0,
            cos_step: 1.0,
            sin_step: 0.0,
            renorm_counter: 0,
        };
        eval.reset(law, len_frames);
        eval
    }

    pub fn reset(&mut self, law: CurveLaw, len_frames: u64) {
        self.law = law;
        self.len_frames = len_frames;
        self.frame_idx = 0;
        self.renorm_counter = 0;
        if len_frames <= 1 {
            self.inv_denom = 0.0;
            self.cos_val = 0.0;
            self.sin_val = 1.0;
            self.cos_step = 1.0;
            self.sin_step = 0.0;
        } else {
            let denom = (len_frames - 1) as f64;
            self.inv_denom = 1.0 / denom;
            let delta = FRAC_PI_2 * self.inv_denom;
            self.cos_step = delta.cos();
            self.sin_step = delta.sin();
            self.cos_val = 1.0;
            self.sin_val = 0.0;
        }
    }

    /// Re-anchors the phasor at an exact frame index (used on resume or tests).
    pub fn seek_to_frame(&mut self, frame_idx: u64) {
        self.frame_idx = frame_idx.min(self.len_frames);
        self.renorm_counter = 0;
        if self.len_frames <= 1 || self.frame_idx + 1 >= self.len_frames {
            self.cos_val = 0.0;
            self.sin_val = 1.0;
        } else if self.frame_idx == 0 {
            self.cos_val = 1.0;
            self.sin_val = 0.0;
        } else {
            let theta = (self.frame_idx as f64) * self.inv_denom * FRAC_PI_2;
            self.cos_val = theta.cos();
            self.sin_val = theta.sin();
        }
    }

    #[inline]
    pub fn frame_idx(&self) -> u64 {
        self.frame_idx
    }

    #[inline]
    pub fn len_frames(&self) -> u64 {
        self.len_frames
    }

    #[inline]
    pub fn is_finished(&self) -> bool {
        self.frame_idx >= self.len_frames
    }

    #[inline]
    pub fn progress_f64(&self) -> f64 {
        if self.len_frames <= 1 {
            1.0
        } else {
            ((self.frame_idx.min(self.len_frames - 1)) as f64 * self.inv_denom).clamp(0.0, 1.0)
        }
    }

    /// Returns the exact gain pair for the current frame and advances by 1 frame.
    #[inline]
    pub fn next_pair(&mut self) -> GainPair {
        if self.len_frames <= 1 {
            self.frame_idx = self.len_frames;
            return GainPair { out: 0.0, in_: 1.0 };
        }
        if self.frame_idx >= self.len_frames {
            return GainPair { out: 0.0, in_: 1.0 };
        }

        let last_idx = self.len_frames - 1;
        let current_idx = self.frame_idx;
        self.frame_idx = current_idx + 1;

        if current_idx == 0 {
            self.advance_phasor();
            return GainPair { out: 1.0, in_: 0.0 };
        }
        if current_idx >= last_idx {
            self.cos_val = 0.0;
            self.sin_val = 1.0;
            return GainPair { out: 0.0, in_: 1.0 };
        }

        let pair = match self.law {
            CurveLaw::EqualPower => {
                let g_out = self.cos_val as f32;
                let g_in = self.sin_val as f32;
                self.advance_phasor();
                GainPair {
                    out: g_out,
                    in_: g_in,
                }
            }
            CurveLaw::EqualGain => {
                let p = (current_idx as f64) * self.inv_denom;
                GainPair {
                    out: (1.0 - p) as f32,
                    in_: p as f32,
                }
            }
            CurveLaw::Compromise45Db => {
                let c = self.cos_val.max(0.0);
                let s = self.sin_val.max(0.0);
                let g_out = (c * c.sqrt()) as f32;
                let g_in = (s * s.sqrt()) as f32;
                self.advance_phasor();
                GainPair {
                    out: g_out,
                    in_: g_in,
                }
            }
        };

        debug_assert!(pair.out.is_finite() && pair.in_.is_finite());
        pair
    }

    #[inline]
    fn advance_phasor(&mut self) {
        let next_c = self.cos_val * self.cos_step - self.sin_val * self.sin_step;
        let next_s = self.sin_val * self.cos_step + self.cos_val * self.sin_step;

        self.renorm_counter = self.renorm_counter.wrapping_add(1);
        if self.renorm_counter >= Self::RENORM_PERIOD {
            self.renorm_counter = 0;
            let norm_sq = next_c * next_c + next_s * next_s;
            let inv_norm = 0.5 * (3.0 - norm_sq);
            self.cos_val = (next_c * inv_norm).clamp(0.0, 1.0);
            self.sin_val = (next_s * inv_norm).clamp(0.0, 1.0);
        } else {
            self.cos_val = next_c.clamp(0.0, 1.0);
            self.sin_val = next_s.clamp(0.0, 1.0);
        }
    }
}

/// **(Comparison Candidate A)** Precomputed quarter-wave cosine lookup table
/// (`2048` intervals / `2049` entries, ~8 KB) with linear interpolation.
///
/// Exploits `sin(p * pi/2) = cos((1 - p) * pi/2)` to share a single quarter-wave
/// table for both outgoing and incoming gains.
#[derive(Debug, Clone)]
pub struct LutGainEvaluator {
    cos_table: [f32; LUT_LEN],
}

impl Default for LutGainEvaluator {
    fn default() -> Self {
        Self::new()
    }
}

impl LutGainEvaluator {
    /// Builds the 2049-entry quarter-wave cosine LUT off the audio thread.
    pub fn new() -> Self {
        let mut cos_table = [0.0_f32; LUT_LEN];
        let inv_n = 1.0 / (LUT_INTERVALS as f64);
        for (i, slot) in cos_table.iter_mut().enumerate() {
            if i == 0 {
                *slot = 1.0;
            } else if i == LUT_INTERVALS {
                *slot = 0.0;
            } else {
                let theta = (i as f64) * inv_n * FRAC_PI_2;
                *slot = theta.cos() as f32;
            }
        }
        Self { cos_table }
    }

    #[inline]
    fn lookup_cos(&self, p: f64) -> f32 {
        if p <= 0.0 {
            return 1.0;
        }
        if p >= 1.0 {
            return 0.0;
        }
        let scaled = p * (LUT_INTERVALS as f64);
        let idx = (scaled as usize).min(LUT_INTERVALS - 1);
        let frac = (scaled - (idx as f64)) as f32;
        let y0 = self.cos_table.get(idx).copied().unwrap_or(0.0);
        let y1 = self.cos_table.get(idx + 1).copied().unwrap_or(0.0);
        y0 + (y1 - y0) * frac
    }

    #[inline]
    pub fn eval(&self, law: CurveLaw, p: f64) -> GainPair {
        if !p.is_finite() || p <= 0.0 {
            return GainPair { out: 1.0, in_: 0.0 };
        }
        if p >= 1.0 {
            return GainPair { out: 0.0, in_: 1.0 };
        }
        match law {
            CurveLaw::EqualPower => GainPair {
                out: self.lookup_cos(p),
                in_: self.lookup_cos(1.0 - p),
            },
            CurveLaw::EqualGain => GainPair {
                out: (1.0 - p) as f32,
                in_: p as f32,
            },
            CurveLaw::Compromise45Db => {
                let c = self.lookup_cos(p).max(0.0);
                let s = self.lookup_cos(1.0 - p).max(0.0);
                GainPair {
                    out: c * c.sqrt(),
                    in_: s * s.sqrt(),
                }
            }
        }
    }
}

/// **(Comparison Candidate B)** Per-block linear gain ramp evaluator.
///
/// Evaluates the exact curve at the first and last frame of a callback block and
/// linearly interpolates across the block. Included for benchmark and error-bound
/// comparison: its midpoint error grows quadratically with block size `B`
/// (`<= ((pi/2) * B / N)^2 / 8`), exceeding `1e-6` for `B >= 512` on a 3 s fade
/// and breaking block-size invariance.
#[derive(Debug, Clone, Copy)]
pub struct BlockRampGainEvaluator {
    cur_out: f64,
    cur_in: f64,
    step_out: f64,
    step_in: f64,
    end_out: f64,
    end_in: f64,
    remaining: usize,
}

impl BlockRampGainEvaluator {
    pub fn for_block(
        law: CurveLaw,
        start_frame: u64,
        block_frames: usize,
        total_len_frames: u64,
    ) -> Self {
        if block_frames == 0 || total_len_frames <= 1 {
            return Self {
                cur_out: 0.0,
                cur_in: 1.0,
                step_out: 0.0,
                step_in: 0.0,
                end_out: 0.0,
                end_in: 1.0,
                remaining: block_frames,
            };
        }
        let denom = (total_len_frames - 1) as f64;
        let p_start = ((start_frame as f64) / denom).clamp(0.0, 1.0);
        let end_frame = start_frame.saturating_add((block_frames - 1) as u64);
        let p_end = ((end_frame as f64) / denom).clamp(0.0, 1.0);

        let (start_out, start_in) = eval_curve_exact_f64(law, p_start);
        let (end_out, end_in) = eval_curve_exact_f64(law, p_end);

        let (step_out, step_in) = if block_frames <= 1 {
            (0.0, 0.0)
        } else {
            let inv = 1.0 / ((block_frames - 1) as f64);
            ((end_out - start_out) * inv, (end_in - start_in) * inv)
        };

        Self {
            cur_out: start_out,
            cur_in: start_in,
            step_out,
            step_in,
            end_out,
            end_in,
            remaining: block_frames,
        }
    }

    #[inline]
    pub fn next_pair(&mut self) -> GainPair {
        if self.remaining == 0 {
            return GainPair {
                out: self.end_out as f32,
                in_: self.end_in as f32,
            };
        }
        let pair = if self.remaining == 1 {
            GainPair {
                out: self.end_out as f32,
                in_: self.end_in as f32,
            }
        } else {
            GainPair {
                out: self.cur_out as f32,
                in_: self.cur_in as f32,
            }
        };
        self.remaining -= 1;
        if self.remaining <= 1 {
            self.cur_out = self.end_out;
            self.cur_in = self.end_in;
        } else {
            self.cur_out += self.step_out;
            self.cur_in += self.step_in;
        }
        pair
    }
}

/// Per-frame linear gain smoother preventing audible clicks during loudness
/// normalization updates, pause/resume micro-fades, and abort ramps.
#[derive(Debug, Clone, Copy)]
pub struct SmoothedGain {
    current: f64,
    target: f64,
    step: f64,
    remaining_frames: u32,
}

impl SmoothedGain {
    pub const fn new(initial: f64) -> Self {
        Self {
            current: initial,
            target: initial,
            step: 0.0,
            remaining_frames: 0,
        }
    }

    #[inline]
    pub fn snap(&mut self, value: f64) {
        let safe = if value.is_finite() { value } else { 1.0 };
        self.current = safe;
        self.target = safe;
        self.step = 0.0;
        self.remaining_frames = 0;
    }

    #[inline]
    pub fn set_target(&mut self, target: f64, ramp_frames: u32) {
        let safe = if target.is_finite() { target } else { 1.0 };
        self.target = safe;
        if ramp_frames <= 1 || (safe - self.current).abs() < 1e-12 {
            self.current = safe;
            self.step = 0.0;
            self.remaining_frames = 0;
            return;
        }
        self.step = (safe - self.current) / f64::from(ramp_frames);
        self.remaining_frames = ramp_frames;
    }

    #[inline]
    pub fn next_f64(&mut self) -> f64 {
        if self.remaining_frames == 0 {
            return self.current;
        }
        self.remaining_frames -= 1;
        if self.remaining_frames == 0 {
            self.current = self.target;
        } else {
            self.current += self.step;
        }
        self.current
    }

    #[inline]
    pub fn current(&self) -> f64 {
        self.current
    }

    #[inline]
    pub fn target(&self) -> f64 {
        self.target
    }

    #[inline]
    pub fn is_ramping(&self) -> bool {
        self.remaining_frames > 0
    }
}
