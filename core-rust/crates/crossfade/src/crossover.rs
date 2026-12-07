//! Linkwitz-Riley 4th-order (LR4) crossover (`100..=200 Hz`, default `150 Hz`),
//! low-band fade policies (`BassSwap`, `SimpleDelay`), LFE handling, optional
//! mono-below-crossover blending, and hint-driven policy selection (R3).
//!
//! # Filter Design
//! Each LR4 branch cascades two identical 2nd-order Butterworth sections
//! (`Q = 1 / sqrt(2)`) designed in `f64` via the bilinear transform with
//! frequency pre-warping (`K = tan(pi * f_c / f_s)`):
//! - At `f_c`: both LPF and HPF are `-6.0206 dB` (`|H| = 0.5`) and strictly in phase
//!   (`-180 deg` and `+180 deg`), so `H_LP4(z) + H_HP4(z)` sums in-phase to an
//!   exact all-pass response with `0.000 dB` magnitude across `0..f_s/2`.
//! - Stopband slope: `24 dB/octave` (`-24.61 dB` at one octave, `-48.20 dB` at two octaves).
//! - Filter state uses `f64` Transposed Direct Form II with denormal flushing to
//!   avoid quantization noise for low `f_c / f_s` ratios (`100 Hz @ 48 kHz`).

use std::f64::consts::{FRAC_1_SQRT_2, FRAC_PI_2, PI, SQRT_2};

use crate::contracts::{LfePolicy, LowBandPolicy, TransitionHints};
use crate::MAX_CHANNELS;

/// Minimum configurable LR4 crossover frequency in Hz.
pub const MIN_CROSSOVER_HZ: f32 = 100.0;

/// Maximum configurable LR4 crossover frequency in Hz.
pub const MAX_CROSSOVER_HZ: f32 = 200.0;

/// Default LR4 crossover frequency in Hz.
pub const DEFAULT_CROSSOVER_HZ: f32 = 150.0;

/// Denormal flush threshold for `f64` filter state variables.
pub const DENORMAL_THRESHOLD_F64: f64 = 1e-30;

/// Smooth entry ramp duration in ms for incoming Track B's lows at `swap_frame`
/// in `BassSwap` mode (prevents clicks on downbeat bass entry without overlapping A's bass).
const BASS_SWAP_ENTRY_RAMP_MS: f64 = 20.0;

/// Smooth ducking ramp duration in ms for `LfePolicy::MuteDuringOverlap`.
const LFE_MUTE_RAMP_MS: f64 = 30.0;

#[inline]
fn flush_denormal_f64(x: f64) -> f64 {
    if x.abs() < DENORMAL_THRESHOLD_F64 {
        0.0
    } else {
        x
    }
}

/// Clamps crossover frequency safely to `100.0..=200.0 Hz` and `< 0.4 * sample_rate`.
#[inline]
pub fn clamp_crossover_hz(crossover_hz: f32, sample_rate_hz: u32) -> f32 {
    let nyquist_guard = (f64::from(sample_rate_hz.max(8_000)) * 0.4) as f32;
    let hi = MAX_CROSSOVER_HZ.min(nyquist_guard);
    if crossover_hz.is_finite() {
        crossover_hz.clamp(MIN_CROSSOVER_HZ.min(hi), hi)
    } else {
        DEFAULT_CROSSOVER_HZ.min(hi)
    }
}

/// 2nd-order biquad coefficients in `f64` (normalized by `a0 = 1`).
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct BiquadCoeffsF64 {
    pub b0: f64,
    pub b1: f64,
    pub b2: f64,
    pub a1: f64,
    pub a2: f64,
}

impl BiquadCoeffsF64 {
    /// Designs a 2nd-order Butterworth low-pass section (`Q = 1 / sqrt(2)`) in `f64`.
    pub fn butterworth_lowpass(crossover_hz: f64, sample_rate_hz: u32) -> Self {
        let sr = f64::from(sample_rate_hz.max(8_000));
        let fc = crossover_hz.clamp(10.0, sr * 0.45);
        let k = (PI * fc / sr).tan();
        let k2 = k * k;
        let norm = 1.0 / (1.0 + SQRT_2 * k + k2);
        let b0 = k2 * norm;
        Self {
            b0,
            b1: 2.0 * b0,
            b2: b0,
            a1: 2.0 * (k2 - 1.0) * norm,
            a2: (1.0 - SQRT_2 * k + k2) * norm,
        }
    }

    /// Designs a 2nd-order Butterworth high-pass section (`Q = 1 / sqrt(2)`) in `f64`.
    pub fn butterworth_highpass(crossover_hz: f64, sample_rate_hz: u32) -> Self {
        let sr = f64::from(sample_rate_hz.max(8_000));
        let fc = crossover_hz.clamp(10.0, sr * 0.45);
        let k = (PI * fc / sr).tan();
        let k2 = k * k;
        let norm = 1.0 / (1.0 + SQRT_2 * k + k2);
        Self {
            b0: norm,
            b1: -2.0 * norm,
            b2: norm,
            a1: 2.0 * (k2 - 1.0) * norm,
            a2: (1.0 - SQRT_2 * k + k2) * norm,
        }
    }
}

/// Transposed Direct Form II biquad filter with `f64` state and denormal protection.
#[derive(Debug, Clone, Copy)]
struct BiquadStateF64 {
    z1: f64,
    z2: f64,
}

impl BiquadStateF64 {
    const fn new() -> Self {
        Self { z1: 0.0, z2: 0.0 }
    }

    #[inline]
    fn reset(&mut self) {
        self.z1 = 0.0;
        self.z2 = 0.0;
    }

    #[inline]
    fn process(&mut self, x: f64, c: &BiquadCoeffsF64) -> f64 {
        let y = c.b0 * x + self.z1;
        let next_z1 = c.b1 * x - c.a1 * y + self.z2;
        let next_z2 = c.b2 * x - c.a2 * y;
        self.z1 = flush_denormal_f64(next_z1);
        self.z2 = flush_denormal_f64(next_z2);
        debug_assert!(y.is_finite());
        y
    }
}

/// Single-channel Linkwitz-Riley 4th-order (LR4) crossover (two cascaded
/// 2nd-order Butterworth LP sections and two cascaded 2nd-order Butterworth HP sections).
#[derive(Debug, Clone, Copy)]
pub struct Lr4Channel {
    lp_coeffs: BiquadCoeffsF64,
    hp_coeffs: BiquadCoeffsF64,
    lp1: BiquadStateF64,
    lp2: BiquadStateF64,
    hp1: BiquadStateF64,
    hp2: BiquadStateF64,
}

impl Lr4Channel {
    pub fn new(crossover_hz: f32, sample_rate_hz: u32) -> Self {
        let fc = f64::from(clamp_crossover_hz(crossover_hz, sample_rate_hz));
        Self {
            lp_coeffs: BiquadCoeffsF64::butterworth_lowpass(fc, sample_rate_hz),
            hp_coeffs: BiquadCoeffsF64::butterworth_highpass(fc, sample_rate_hz),
            lp1: BiquadStateF64::new(),
            lp2: BiquadStateF64::new(),
            hp1: BiquadStateF64::new(),
            hp2: BiquadStateF64::new(),
        }
    }

    /// Updates crossover coefficients without allocating. Preserves state if
    /// parameters are unchanged; flushes state only on explicit [`Self::reset`].
    pub fn set_crossover(&mut self, crossover_hz: f32, sample_rate_hz: u32) {
        let fc = f64::from(clamp_crossover_hz(crossover_hz, sample_rate_hz));
        self.lp_coeffs = BiquadCoeffsF64::butterworth_lowpass(fc, sample_rate_hz);
        self.hp_coeffs = BiquadCoeffsF64::butterworth_highpass(fc, sample_rate_hz);
    }

    /// Resets all 4 biquad delay states to zero.
    pub fn reset(&mut self) {
        self.lp1.reset();
        self.lp2.reset();
        self.hp1.reset();
        self.hp2.reset();
    }

    /// Splits one sample `x` into `(low, high)` such that `low + high` has flat
    /// unity magnitude (`0.000 dB`) across all frequencies `0..f_s/2`.
    #[inline]
    pub fn split(&mut self, x: f32) -> (f32, f32) {
        let xf = if x.is_finite() { f64::from(x) } else { 0.0 };
        let lp_mid = self.lp1.process(xf, &self.lp_coeffs);
        let low = self.lp2.process(lp_mid, &self.lp_coeffs);
        let hp_mid = self.hp1.process(xf, &self.hp_coeffs);
        let high = self.hp2.process(hp_mid, &self.hp_coeffs);
        debug_assert!(low.is_finite() && high.is_finite());
        (low as f32, high as f32)
    }

    #[inline]
    pub fn lp_coeffs(&self) -> BiquadCoeffsF64 {
        self.lp_coeffs
    }

    #[inline]
    pub fn hp_coeffs(&self) -> BiquadCoeffsF64 {
        self.hp_coeffs
    }
}

/// Fixed-size bank of identical [`Lr4Channel`] crossovers for up to [`MAX_CHANNELS`]
/// (16) planar channels. Strictly inline (zero heap allocations, identical phase
/// and magnitude across all non-LFE channels).
#[derive(Debug, Clone, Copy)]
pub struct MultiChannelLr4 {
    channels: [Lr4Channel; MAX_CHANNELS],
    crossover_hz: f32,
    sample_rate_hz: u32,
}

impl MultiChannelLr4 {
    pub fn new(crossover_hz: f32, sample_rate_hz: u32) -> Self {
        let fc = clamp_crossover_hz(crossover_hz, sample_rate_hz);
        let proto = Lr4Channel::new(fc, sample_rate_hz);
        Self {
            channels: [proto; MAX_CHANNELS],
            crossover_hz: fc,
            sample_rate_hz: sample_rate_hz.max(8_000),
        }
    }

    /// Updates crossover frequency/sample rate identically across all 16 channels.
    /// Zero allocations; no-op if already configured to identical parameters.
    pub fn configure(&mut self, crossover_hz: f32, sample_rate_hz: u32) {
        let sr = sample_rate_hz.max(8_000);
        let fc = clamp_crossover_hz(crossover_hz, sr);
        if (self.crossover_hz - fc).abs() < 1e-4 && self.sample_rate_hz == sr {
            return;
        }
        self.crossover_hz = fc;
        self.sample_rate_hz = sr;
        for ch in self.channels.iter_mut() {
            ch.set_crossover(fc, sr);
        }
    }

    /// Resets all channel filter states to zero. Zero allocations.
    pub fn reset(&mut self) {
        for ch in self.channels.iter_mut() {
            ch.reset();
        }
    }

    #[inline]
    pub fn crossover_hz(&self) -> f32 {
        self.crossover_hz
    }

    #[inline]
    pub fn channel_mut(&mut self, ch_idx: usize) -> Option<&mut Lr4Channel> {
        self.channels.get_mut(ch_idx)
    }

    #[inline]
    pub fn channels_mut(&mut self) -> &mut [Lr4Channel; MAX_CHANNELS] {
        &mut self.channels
    }
}

/// User/system preference for low-band policy selection.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum LowBandMode {
    /// Automatically choose `FullBand`, `BassSwap`, or `SimpleDelay` from `TransitionHints`.
    #[default]
    Auto,
    /// Always keep single full-band equal-power mixing (no crossover split).
    ForceFullBand,
    /// Force beat-aligned (or midpoint) bass swap.
    ForceBassSwap,
    /// Force simple delayed low-band crossfade.
    ForceSimpleDelay,
}

/// Configuration knobs for automatic low-band policy selection.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct LowBandConfig {
    pub mode: LowBandMode,
    /// LR4 crossover frequency (`100..=200 Hz`, default `150 Hz`).
    pub crossover_hz: f32,
    /// Sum low band (`< crossover_hz`) to mono during overlap.
    /// Off by default to preserve multichannel/wide stereo spatial bass cues;
    /// recommended opt-in for stereo club/kick-dominant playlists.
    pub mono_below_crossover: bool,
    /// Policy for the dedicated LFE channel (if present in the channel layout).
    pub lfe_policy: LfePolicy,
    /// Minimum `low_band_energy_ratio` in `BassHints` to consider a track bass-heavy.
    pub bass_heavy_threshold: f64,
    /// Minimum local tempo confidence required on both tracks to engage `BassSwap`.
    pub min_tempo_confidence: f64,
    /// Delay ratio for incoming lows in `SimpleDelay` mode (clamped to `0.25..=0.50`).
    pub simple_delay_ratio: f64,
}

impl Default for LowBandConfig {
    fn default() -> Self {
        Self {
            mode: LowBandMode::Auto,
            crossover_hz: DEFAULT_CROSSOVER_HZ,
            mono_below_crossover: false,
            lfe_policy: LfePolicy::FollowLowBand,
            bass_heavy_threshold: 0.25,
            min_tempo_confidence: 0.65,
            simple_delay_ratio: 0.35,
        }
    }
}

/// Outgoing and incoming low-band scalar gains at one crossfade frame.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct LowBandGainPair {
    pub out: f64,
    pub in_: f64,
}

/// Evaluates low-band gains `(g_low_out, g_low_in)` at frame `frame_idx` within
/// a crossfade of `len_frames` frames.
///
/// Guarantees exact endpoints:
/// - At `frame_idx == 0`: `(1.0, 0.0)`
/// - At `frame_idx >= len_frames - 1`: `(0.0, 1.0)`
///
/// In `BassSwap` mode, A's lows fade out smoothly over `swap_len_frames` (~1 beat)
/// reaching `0.0` at `swap_frame` while B's lows are held at `0.0` until `swap_frame`
/// and then enter cleanly over a crisp ~20 ms raised-cosine ramp — preventing both
/// bass-region level bumps (`<= 0 dB`) and comb-filter notches from overlapping sub-bass.
#[inline]
pub fn eval_low_band_gains(
    policy: LowBandPolicy,
    frame_idx: u64,
    len_frames: u64,
    sample_rate_hz: u32,
    high_out: f64,
    high_in: f64,
) -> LowBandGainPair {
    if len_frames <= 1 {
        return LowBandGainPair { out: 0.0, in_: 1.0 };
    }
    let last_idx = len_frames - 1;
    if frame_idx == 0 {
        return LowBandGainPair { out: 1.0, in_: 0.0 };
    }
    if frame_idx >= last_idx {
        return LowBandGainPair { out: 0.0, in_: 1.0 };
    }

    match policy {
        LowBandPolicy::FullBand => LowBandGainPair {
            out: high_out,
            in_: high_in,
        },
        LowBandPolicy::BassSwap {
            swap_frame,
            swap_len_frames,
            ..
        } => {
            let entry_ramp = (((f64::from(sample_rate_hz.max(8_000)) * BASS_SWAP_ENTRY_RAMP_MS)
                / 1000.0)
                .round()
                .max(1.0) as u64)
                .min((len_frames / 4).max(1));

            // Keep swap_frame strictly inside [1, last_idx - entry_ramp] so A has room
            // to fade out and B has room for a click-free raised-cosine entry before p = 1.
            let max_swap = last_idx.saturating_sub(entry_ramp).max(1);
            let clamped_swap = swap_frame.clamp(1, max_swap);
            let clamped_fade_len = swap_len_frames.clamp(1, clamped_swap);
            let swap_start = clamped_swap.saturating_sub(clamped_fade_len);

            let g_out = if frame_idx <= swap_start {
                1.0
            } else if frame_idx >= clamped_swap {
                0.0
            } else {
                let u = ((frame_idx - swap_start) as f64) / (clamped_fade_len as f64);
                (u * FRAC_PI_2).cos().clamp(0.0, 1.0)
            };

            let g_in = if frame_idx < clamped_swap {
                0.0
            } else {
                let elapsed = frame_idx - clamped_swap;
                if elapsed >= entry_ramp {
                    1.0
                } else {
                    let u = (elapsed as f64) / (entry_ramp as f64);
                    (0.5 - 0.5 * (PI * u).cos()).clamp(0.0, 1.0)
                }
            };

            LowBandGainPair {
                out: g_out,
                in_: g_in,
            }
        }
        LowBandPolicy::SimpleDelay {
            delay_in_frames,
            fade_out_len_frames,
            ..
        } => {
            // Enforce R3 bounds: delay B's lows by 25%..=50% of transition length.
            let min_delay = (len_frames / 4).max(1);
            let max_delay = (len_frames / 2).max(min_delay);
            let clamped_delay = delay_in_frames.clamp(min_delay, max_delay.min(last_idx));
            let clamped_out_len = fade_out_len_frames.clamp(1, last_idx);

            let g_out = if frame_idx >= clamped_out_len {
                0.0
            } else {
                let u = (frame_idx as f64) / (clamped_out_len as f64);
                (u * FRAC_PI_2).cos().clamp(0.0, 1.0)
            };

            let g_in = if frame_idx <= clamped_delay {
                0.0
            } else {
                let in_span = last_idx.saturating_sub(clamped_delay).max(1);
                let u = ((frame_idx - clamped_delay) as f64) / (in_span as f64);
                (u * FRAC_PI_2).sin().clamp(0.0, 1.0)
            };

            LowBandGainPair {
                out: g_out,
                in_: g_in,
            }
        }
    }
}

/// Evaluates LFE channel gains according to [`LfePolicy`].
///
/// Always exact at endpoints: `(1.0, 0.0)` at `p = 0`, `(0.0, 1.0)` at `p = 1`.
#[inline]
pub fn eval_lfe_gains(
    lfe_policy: LfePolicy,
    frame_idx: u64,
    len_frames: u64,
    sample_rate_hz: u32,
    high_out: f64,
    high_in: f64,
    low_pair: LowBandGainPair,
) -> LowBandGainPair {
    if len_frames <= 1 {
        return LowBandGainPair { out: 0.0, in_: 1.0 };
    }
    let last_idx = len_frames - 1;
    if frame_idx == 0 {
        return LowBandGainPair { out: 1.0, in_: 0.0 };
    }
    if frame_idx >= last_idx {
        return LowBandGainPair { out: 0.0, in_: 1.0 };
    }

    match lfe_policy {
        LfePolicy::FollowCurve => LowBandGainPair {
            out: high_out,
            in_: high_in,
        },
        LfePolicy::FollowLowBand => low_pair,
        LfePolicy::MuteDuringOverlap => {
            let ramp = (((f64::from(sample_rate_hz.max(8_000)) * LFE_MUTE_RAMP_MS) / 1000.0)
                .round()
                .max(1.0) as u64)
                .min((len_frames / 4).max(1));

            let g_out = if frame_idx < ramp {
                let u = (frame_idx as f64) / (ramp as f64);
                (0.5 + 0.5 * (PI * u).cos()).clamp(0.0, 1.0)
            } else {
                0.0
            };

            let in_start = last_idx.saturating_sub(ramp);
            let g_in = if frame_idx > in_start {
                let u = ((frame_idx - in_start) as f64) / (ramp as f64);
                (0.5 - 0.5 * (PI * u).cos()).clamp(0.0, 1.0)
            } else {
                0.0
            };

            LowBandGainPair {
                out: g_out,
                in_: g_in,
            }
        }
    }
}

/// Smoothly blends mono-below-crossover from `0.0` at `p = 0`, up to `1.0` across
/// the interior of the overlap, and back to `0.0` at `p = 1`, so endpoint spatial
/// stereo/surround cues are completely untouched.
#[inline]
pub fn eval_mono_blend(enabled: bool, frame_idx: u64, len_frames: u64, sample_rate_hz: u32) -> f32 {
    if !enabled || len_frames <= 2 {
        return 0.0;
    }
    let last_idx = len_frames - 1;
    if frame_idx == 0 || frame_idx >= last_idx {
        return 0.0;
    }
    let ramp = (((f64::from(sample_rate_hz.max(8_000)) * 0.050).round()).max(1.0) as u64)
        .min((len_frames / 4).max(1));

    let blend = if frame_idx < ramp {
        let u = (frame_idx as f64) / (ramp as f64);
        0.5 - 0.5 * (PI * u).cos()
    } else if frame_idx > last_idx.saturating_sub(ramp) {
        let rem = last_idx.saturating_sub(frame_idx);
        let u = (rem as f64) / (ramp as f64);
        0.5 - 0.5 * (PI * u).cos()
    } else {
        1.0
    };
    blend.clamp(0.0, 1.0) as f32
}

/// Selects the appropriate [`LowBandPolicy`] from user configuration and Python
/// [`TransitionHints`] (bass-heaviness, kick dominance, tempo confidence).
///
/// - `ForceFullBand` / `ForceBassSwap` / `ForceSimpleDelay`: honor explicit override.
/// - `Auto`:
///   - Neither track bass-heavy nor kick-dominant -> `FullBand` (zero crossover cost).
///   - Bass-heavy or kick-dominant + high tempo confidence on both tracks -> `BassSwap`
///     with `swap_len_frames ~= 1 beat` aligned to `aligned_downbeat_offset_frames` (or midpoint).
///   - Bass-heavy or kick-dominant + missing/low tempo confidence -> `SimpleDelay`
///     (delay B's lows by `25..=50%`, default `35%`, shorten A's low fade to `30%`).
pub fn select_low_band_policy(
    config: LowBandConfig,
    hints_out: Option<&TransitionHints>,
    hints_in: Option<&TransitionHints>,
    len_frames: u64,
    sample_rate_hz: u32,
    channels: usize,
    aligned_downbeat_offset_frames: Option<u64>,
) -> LowBandPolicy {
    if len_frames <= 2 {
        return LowBandPolicy::FullBand;
    }
    let crossover_hz = clamp_crossover_hz(config.crossover_hz, sample_rate_hz);
    // Preserve multichannel bed bass localization by only enabling mono-below-crossover on stereo.
    let mono_below = config.mono_below_crossover && channels == 2;

    let make_bass_swap = |bpm: f64| -> LowBandPolicy {
        let safe_bpm = if bpm.is_finite() && (40.0..=240.0).contains(&bpm) {
            bpm
        } else {
            120.0
        };
        let one_beat_frames =
            ((f64::from(sample_rate_hz.max(8_000)) * 60.0) / safe_bpm).round() as u64;
        let min_swap_len = (len_frames / 10).max(1);
        let max_swap_len = ((len_frames * 35) / 100).max(min_swap_len);
        let swap_len_frames = one_beat_frames.clamp(min_swap_len, max_swap_len);
        let default_swap_frame = len_frames / 2;
        let swap_frame = aligned_downbeat_offset_frames
            .unwrap_or(default_swap_frame)
            .clamp(swap_len_frames.max(1), len_frames.saturating_sub(1).max(1));

        LowBandPolicy::BassSwap {
            crossover_hz,
            swap_frame,
            swap_len_frames,
            mono_below_crossover: mono_below,
            lfe_policy: config.lfe_policy,
        }
    };

    let make_simple_delay = || -> LowBandPolicy {
        let ratio = if config.simple_delay_ratio.is_finite() {
            config.simple_delay_ratio.clamp(0.25, 0.50)
        } else {
            0.35
        };
        let delay_in_frames = ((len_frames as f64) * ratio).round() as u64;
        // Shorten A's low fade slightly ahead of B's entry so double-bass never overlaps.
        let fade_out_len_frames = ((len_frames as f64) * (ratio - 0.05).max(0.20)).round() as u64;
        LowBandPolicy::SimpleDelay {
            crossover_hz,
            delay_in_frames: delay_in_frames.clamp(1, len_frames.saturating_sub(1).max(1)),
            fade_out_len_frames: fade_out_len_frames.clamp(1, len_frames.saturating_sub(1).max(1)),
            mono_below_crossover: mono_below,
            lfe_policy: config.lfe_policy,
        }
    };

    let avg_bpm = match (hints_out, hints_in) {
        (Some(a), Some(b)) if a.tempo.tail.bpm > 0.0 && b.tempo.head.bpm > 0.0 => {
            0.5 * (a.tempo.tail.bpm + b.tempo.head.bpm)
        }
        (Some(a), _) if a.tempo.tail.bpm > 0.0 => a.tempo.tail.bpm,
        (_, Some(b)) if b.tempo.head.bpm > 0.0 => b.tempo.head.bpm,
        _ => 120.0,
    };

    match config.mode {
        LowBandMode::ForceFullBand => LowBandPolicy::FullBand,
        LowBandMode::ForceBassSwap => make_bass_swap(avg_bpm),
        LowBandMode::ForceSimpleDelay => make_simple_delay(),
        LowBandMode::Auto => {
            let is_bass_heavy = |h: &TransitionHints| {
                h.bass.kick_dominant || h.bass.low_band_energy_ratio >= config.bass_heavy_threshold
            };
            let bass_conflict = hints_out.is_some_and(is_bass_heavy)
                || hints_in.is_some_and(is_bass_heavy);

            if !bass_conflict {
                // Without hints, default safely to FullBand; with low-bass tracks, stay FullBand.
                return LowBandPolicy::FullBand;
            }

            let high_tempo_conf = match (hints_out, hints_in) {
                (Some(a), Some(b)) => {
                    a.tempo.tail.confidence >= config.min_tempo_confidence
                        && b.tempo.head.confidence >= config.min_tempo_confidence
                        && a.tempo.tail.bpm > 0.0
                        && b.tempo.head.bpm > 0.0
                }
                _ => false,
            };

            if high_tempo_conf {
                make_bass_swap(avg_bpm)
            } else {
                make_simple_delay()
            }
        }
    }
}

/// Helper verifying the theoretical `1/sqrt(2)` Butterworth Q constant is in use.
#[inline]
pub const fn butterworth_q() -> f64 {
    FRAC_1_SQRT_2
}
