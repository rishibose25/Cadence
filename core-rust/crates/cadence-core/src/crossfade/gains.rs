#![forbid(unsafe_code)]
#![cfg_attr(
    not(test),
    deny(
        clippy::unwrap_used,
        clippy::expect_used,
        clippy::panic,
        clippy::indexing_slicing
    )
)]

use std::f64::consts::FRAC_PI_2;
use std::sync::OnceLock;

use crate::crossfade::contracts::{CurveLaw, DEFAULT_SILENCE_THRESHOLD_DBFS};

/// Number of intervals in the quarter-wave lookup table `[0, pi/2]`.
/// With `N = 2048`, step `h = pi / 4096 = 7.67e-4 rad`, linear interpolation error bound
/// `|e| <= (h^2 / 8) * max|f''| = 7.35e-8`, yielding `g_out^2 + g_in^2 = 1` well within `3e-7`.
pub const GAIN_LUT_INTERVALS: usize = 2048;
pub const GAIN_LUT_POINTS: usize = GAIN_LUT_INTERVALS + 1;

static GLOBAL_GAIN_LUT: OnceLock<Box<GainLut>> = OnceLock::new();

/// Exact reference crossfade gains computed in `f64` for validation and table generation.
#[inline]
pub fn exact_curve_gains_f64(law: CurveLaw, progress: f64) -> (f64, f64) {
    let p = progress.clamp(0.0, 1.0);
    if p <= 0.0 {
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

/// Strategy (a): Precomputed quarter-wave lookup table with linear interpolation.
///
/// Memory footprint: ~16.4 KiB (`2 * 2049 * 4` bytes), fits in L1 data cache.
/// Stateless w.r.t. sample index, so pause/resume, fast-fade re-anchoring, non-uniform
/// tempo-ramped progress, and arbitrary block sizes `1..=8192` introduce zero phase drift.
pub struct GainLut {
    cos_quarter: [f32; GAIN_LUT_POINTS],
    cos15_quarter: [f32; GAIN_LUT_POINTS],
}

impl GainLut {
    pub fn global() -> &'static GainLut {
        GLOBAL_GAIN_LUT.get_or_init(|| Box::new(Self::build()))
    }

    pub fn build() -> Self {
        let cos_quarter = std::array::from_fn(|i| {
            if i == 0 {
                1.0
            } else if i >= GAIN_LUT_INTERVALS {
                0.0
            } else {
                let theta = (i as f64 / GAIN_LUT_INTERVALS as f64) * FRAC_PI_2;
                theta.cos() as f32
            }
        });
        let cos15_quarter = std::array::from_fn(|i| {
            if i == 0 {
                1.0
            } else if i >= GAIN_LUT_INTERVALS {
                0.0
            } else {
                let theta = (i as f64 / GAIN_LUT_INTERVALS as f64) * FRAC_PI_2;
                let c = theta.cos();
                (c * c.sqrt()) as f32
            }
        });
        Self {
            cos_quarter,
            cos15_quarter,
        }
    }

    #[inline]
    pub fn eval(&self, law: CurveLaw, progress: f32) -> (f32, f32) {
        let p = if progress.is_finite() {
            progress.clamp(0.0, 1.0)
        } else {
            0.0
        };
        if p <= 0.0 {
            return (1.0, 0.0);
        }
        if p >= 1.0 {
            return (0.0, 1.0);
        }

        match law {
            CurveLaw::EqualGain => (1.0 - p, p),
            CurveLaw::EqualPower => (
                lookup_symmetric(&self.cos_quarter, p),
                lookup_symmetric(&self.cos_quarter, 1.0 - p),
            ),
            CurveLaw::Compromise45Db => (
                lookup_symmetric(&self.cos15_quarter, p),
                lookup_symmetric(&self.cos15_quarter, 1.0 - p),
            ),
        }
    }
}

#[inline]
fn lookup_symmetric(table: &[f32; GAIN_LUT_POINTS], p: f32) -> f32 {
    let scaled = p * (GAIN_LUT_INTERVALS as f32);
    let idx = (scaled as usize).min(GAIN_LUT_INTERVALS - 1);
    let frac = scaled - (idx as f32);
    let y0 = table.get(idx).copied().unwrap_or(0.0);
    let y1 = table.get(idx + 1).copied().unwrap_or(0.0);
    y0 + (y1 - y0) * frac
}

/// Strategy (b): Per-block linear gain ramp evaluated at block endpoints `[p0, p1]`.
///
/// Provided for error-bound analysis and benchmarking against `GainLut` and `RotatingPhasor`.
/// Un-subdivided chord ramps exceed the `1e-6` equal-power error budget for large block sizes
/// (e.g. `8192` frames over a `3 s` fade has chord sagitta `~1.18e-3`).
#[derive(Debug, Clone, Copy)]
pub struct PerBlockGainRamp {
    out_start: f32,
    out_step: f32,
    in_start: f32,
    in_step: f32,
    frame_idx: usize,
}

impl PerBlockGainRamp {
    pub fn new(law: CurveLaw, start_p: f64, end_p: f64, block_frames: usize) -> Self {
        let (out_0, in_0) = exact_curve_gains_f64(law, start_p);
        let (out_1, in_1) = exact_curve_gains_f64(law, end_p);
        let denom = block_frames.max(1) as f64;
        Self {
            out_start: out_0 as f32,
            out_step: ((out_1 - out_0) / denom) as f32,
            in_start: in_0 as f32,
            in_step: ((in_1 - in_0) / denom) as f32,
            frame_idx: 0,
        }
    }

    #[inline]
    pub fn next_gains(&mut self) -> (f32, f32) {
        let k = self.frame_idx as f32;
        self.frame_idx = self.frame_idx.saturating_add(1);
        (
            (self.out_start + self.out_step * k).clamp(0.0, 1.0),
            (self.in_start + self.in_step * k).clamp(0.0, 1.0),
        )
    }
}

/// Strategy (c): `f64` coupled-form rotating-phasor recurrence for `EqualPower`.
///
/// Provided for error-bound analysis and benchmarking against `GainLut`.
/// Drift over 576,000 samples (12 s @ 48 kHz) in `f64` is `< 1e-10`, though any non-uniform
/// progress change (pause/resume, tempo ramp, fast-fade re-anchor) requires re-seeding via
/// `sin`/`cos`, and `Compromise45Db` still incurs a per-sample `sqrt`.
#[derive(Debug, Clone, Copy)]
pub struct RotatingPhasor {
    c: f64,
    s: f64,
    cos_step: f64,
    sin_step: f64,
}

impl RotatingPhasor {
    pub fn new(start_p: f64, total_frames: u64) -> Self {
        let theta0 = start_p.clamp(0.0, 1.0) * FRAC_PI_2;
        let d_theta = FRAC_PI_2 / (total_frames.max(1) as f64);
        Self {
            c: theta0.cos(),
            s: theta0.sin(),
            cos_step: d_theta.cos(),
            sin_step: d_theta.sin(),
        }
    }

    #[inline]
    pub fn next_equal_power_gains(&mut self) -> (f32, f32) {
        let out_g = self.c.clamp(0.0, 1.0) as f32;
        let in_g = self.s.clamp(0.0, 1.0) as f32;
        let next_c = self.c * self.cos_step - self.s * self.sin_step;
        let next_s = self.s * self.cos_step + self.c * self.sin_step;
        self.c = next_c;
        self.s = next_s;
        (out_g, in_g)
    }
}

/// Converts a gain in decibels to a linear amplitude multiplier, sanitizing non-finite values.
#[inline]
pub fn db_to_linear(db: f32) -> f32 {
    if !db.is_finite() {
        return 1.0;
    }
    10.0_f32.powf(db.clamp(-96.0, 24.0) * 0.05)
}

/// Computes pre-mix normalization gain in dB from measured integrated LUFS to `target_lufs`
/// (e.g. `-14.0 LUFS`), clamped and peak-protected against `true_peak_dbtp` so normalized
/// peaks respect `max_peak_dbfs` (e.g. `-1.0 dBFS` headroom).
pub fn compute_loudness_gain_db(
    integrated_lufs: Option<f32>,
    true_peak_dbtp: Option<f32>,
    target_lufs: f32,
    max_peak_dbfs: f32,
) -> f32 {
    let raw_gain = match integrated_lufs {
        Some(lufs) if lufs.is_finite() => (target_lufs - lufs).clamp(-18.0, 12.0),
        _ => 0.0,
    };
    match true_peak_dbtp {
        Some(tp) if tp.is_finite() => {
            let max_allowed = max_peak_dbfs - tp;
            raw_gain.min(max_allowed).clamp(-24.0, 12.0)
        }
        _ => raw_gain,
    }
}

/// Click-free per-sample linear gain smoother using a raised-cosine ramp over a fixed
/// smoothing window (e.g. 5–10 ms).
#[derive(Debug, Clone, Copy)]
pub struct GainSmoother {
    current: f32,
    start: f32,
    target: f32,
    total_frames: u32,
    elapsed_frames: u32,
}

impl GainSmoother {
    pub fn new(initial: f32) -> Self {
        let safe = if initial.is_finite() { initial } else { 1.0 };
        Self {
            current: safe,
            start: safe,
            target: safe,
            total_frames: 0,
            elapsed_frames: 0,
        }
    }

    pub fn set_immediate(&mut self, value: f32) {
        let safe = if value.is_finite() { value } else { 1.0 };
        self.current = safe;
        self.start = safe;
        self.target = safe;
        self.total_frames = 0;
        self.elapsed_frames = 0;
    }

    pub fn set_target(&mut self, target: f32, ramp_frames: u32) {
        let safe = if target.is_finite() { target } else { 1.0 };
        if (safe - self.target).abs() <= 1e-6 {
            return;
        }
        if ramp_frames == 0 {
            self.set_immediate(safe);
            return;
        }
        self.start = self.current;
        self.target = safe;
        self.total_frames = ramp_frames;
        self.elapsed_frames = 0;
    }

    #[inline]
    pub fn current(&self) -> f32 {
        self.current
    }

    #[inline]
    pub fn is_ramping(&self) -> bool {
        self.elapsed_frames < self.total_frames && self.total_frames > 0
    }

    #[inline]
    pub fn next(&mut self) -> f32 {
        if self.total_frames == 0 || self.elapsed_frames >= self.total_frames {
            self.current = self.target;
            return self.target;
        }
        self.elapsed_frames = self.elapsed_frames.saturating_add(1);
        let t = (self.elapsed_frames as f32) / (self.total_frames as f32);
        let smooth = 0.5 - 0.5 * (std::f32::consts::PI * t).cos();
        self.current = self.start + (self.target - self.start) * smooth;
        self.current
    }
}

/// Scans planar audio channels to determine `(lead_in_frames, lead_out_frames)` silence bounds
/// below `threshold_dbfs` (defaults to `-60.0 dBFS` when invalid).
///
/// `lead_in_frames` is the index of the first frame whose cross-channel peak exceeds the
/// threshold; `lead_out_frames` is the count of trailing silent frames after the last active
/// frame. If the entire buffer is silent, returns `(total_frames, 0)`.
pub fn trim_silence_bounds(
    planar: &[&[f32]],
    frames: usize,
    threshold_dbfs: f32,
) -> (usize, usize) {
    let thresh_db = if threshold_dbfs.is_finite() {
        threshold_dbfs.clamp(-120.0, -6.0)
    } else {
        DEFAULT_SILENCE_THRESHOLD_DBFS
    };
    let threshold = db_to_linear(thresh_db);

    let mut usable_frames = frames;
    for ch in planar.iter() {
        usable_frames = usable_frames.min(ch.len());
    }
    if usable_frames == 0 || planar.is_empty() {
        return (0, 0);
    }

    let mut first_active: Option<usize> = None;
    let mut last_active: usize = 0;

    for ch in planar.iter() {
        if let Some(pos) = ch
            .iter()
            .take(usable_frames)
            .position(|&s| s.is_finite() && s.abs() > threshold)
        {
            first_active = Some(match first_active {
                Some(prev) => prev.min(pos),
                None => pos,
            });
        }
        if let Some(rpos) = ch
            .iter()
            .take(usable_frames)
            .rposition(|&s| s.is_finite() && s.abs() > threshold)
        {
            last_active = last_active.max(rpos);
        }
    }

    match first_active {
        None => (usable_frames, 0),
        Some(lead_in) => {
            let lead_out = usable_frames.saturating_sub(last_active.saturating_add(1));
            (lead_in, lead_out)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn equal_power_lut_meets_1e6_power_and_exact_error_bounds() {
        let lut = GainLut::global();
        let steps = 10_000usize;
        let mut max_power_err = 0.0f64;
        let mut max_curve_err = 0.0f64;

        for i in 0..=steps {
            let p = i as f64 / steps as f64;
            let (g_out, g_in) = lut.eval(CurveLaw::EqualPower, p as f32);
            let (ref_out, ref_in) = exact_curve_gains_f64(CurveLaw::EqualPower, p);
            let power = (g_out as f64) * (g_out as f64) + (g_in as f64) * (g_in as f64);
            max_power_err = max_power_err.max((power - 1.0).abs());
            max_curve_err = max_curve_err.max((g_out as f64 - ref_out).abs());
            max_curve_err = max_curve_err.max((g_in as f64 - ref_in).abs());
        }

        assert!(
            max_power_err < 1e-6,
            "EqualPower LUT power deviation {max_power_err} exceeded 1e-6"
        );
        assert!(
            max_curve_err < 5e-7,
            "EqualPower LUT curve deviation {max_curve_err} exceeded 5e-7"
        );
        assert_eq!(lut.eval(CurveLaw::EqualPower, 0.0), (1.0, 0.0));
        assert_eq!(lut.eval(CurveLaw::EqualPower, 1.0), (0.0, 1.0));
    }

    #[test]
    fn equal_gain_and_compromise_45db_center_levels_match_spec() {
        let lut = GainLut::global();

        let (eg_out, eg_in) = lut.eval(CurveLaw::EqualGain, 0.5);
        assert!((eg_out - 0.5).abs() < 1e-6);
        assert!((eg_in - 0.5).abs() < 1e-6);
        assert!(((eg_out + eg_in) - 1.0).abs() < 1e-6);

        let (c_out, c_in) = lut.eval(CurveLaw::Compromise45Db, 0.5);
        let center_db = 20.0 * (c_out as f64).log10();
        assert!(
            (center_db - (-4.5154)).abs() < 0.05,
            "Compromise center should be ~-4.5 dB, got {center_db} dB"
        );
        assert!((c_out - c_in).abs() < 1e-6);
    }

    #[test]
    fn gain_evaluation_strategies_error_comparison() {
        let lut = GainLut::global();
        // 3s fade @ 44.1kHz with worst-case 8192-frame block:
        let total_frames = 44_100u64 * 3;
        let block = 8192usize;

        let mut ramp = PerBlockGainRamp::new(
            CurveLaw::EqualPower,
            0.0,
            block as f64 / total_frames as f64,
            block,
        );
        let mut phasor = RotatingPhasor::new(0.0, total_frames);

        let mut max_err_lut = 0.0f64;
        let mut max_err_ramp = 0.0f64;
        let mut max_err_phasor = 0.0f64;

        for k in 0..block {
            let p = k as f64 / total_frames as f64;
            let (ref_out, ref_in) = exact_curve_gains_f64(CurveLaw::EqualPower, p);
            let (lut_out, lut_in) = lut.eval(CurveLaw::EqualPower, p as f32);
            let (ramp_out, ramp_in) = ramp.next_gains();
            let (ph_out, ph_in) = phasor.next_equal_power_gains();

            max_err_lut = max_err_lut
                .max((lut_out as f64 - ref_out).abs())
                .max((lut_in as f64 - ref_in).abs());
            max_err_ramp = max_err_ramp
                .max((ramp_out as f64 - ref_out).abs())
                .max((ramp_in as f64 - ref_in).abs());
            max_err_phasor = max_err_phasor
                .max((ph_out as f64 - ref_out).abs())
                .max((ph_in as f64 - ref_in).abs());
        }

        assert!(max_err_lut < 1e-6, "LUT error {max_err_lut}");
        assert!(max_err_phasor < 1e-6, "Phasor error {max_err_phasor}");
        // Un-subdivided 8192-frame chord violates 1e-6 as mathematically predicted (~1.18e-3).
        assert!(
            max_err_ramp > 5e-4,
            "Expected un-subdivided 8192-frame ramp error > 5e-4, got {max_err_ramp}"
        );
    }

    #[test]
    fn silence_trimmer_respects_60dbfs_threshold() {
        let mut ch0 = vec![0.0005f32; 100]; // -66 dBFS (below -60 dBFS)
        ch0.extend(vec![0.2f32; 50]);
        ch0.extend(vec![0.0002f32; 30]);

        let mut ch1 = vec![0.0f32; 180];
        ch1[110] = 0.01; // active inside region

        let planes = [ch0.as_slice(), ch1.as_slice()];
        let (lead_in, lead_out) = trim_silence_bounds(&planes, 180, -60.0);
        assert_eq!(lead_in, 100);
        assert_eq!(lead_out, 30);
    }
}
