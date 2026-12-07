//! Spatial audio integration, channel-layout adaptation, verified up/downmix
//! matrices, optional stereo-width continuity, and pre-spatializer crossfade
//! pipeline (Requirement R4).
//!
//! # Architectural Rule (R4)
//! Crossfading ALWAYS occurs **before** any spatial renderer or virtualizer so
//! the spatializer runs once on the mixed bus and its internal state (HRTF
//! filters, head-tracking orientation, reverb tails) is never reset or
//! double-processed across track transitions.
//!
//! When the platform renders spatial audio downstream (e.g., Android's system
//! `Spatializer` on API 32+ with a multichannel AAudio/Oboe stream), Cadence
//! operates in [`SpatialOutputMode::PlatformNativeBed`] and delivers the mixed
//! native channel bed directly without pre-virtualization.
//!
//! # Channel-Order & Downmix Standards
//! Canonical SMPTE / ITU-R BS.2051 / Android `AudioFormat.CHANNEL_OUT_*` order:
//! - `Mono` (1): `[C]`
//! - `Stereo` (2): `[L, R]`
//! - `Quad` (4): `[L, R, Ls, Rs]`
//! - `Surround51` (6): `[L, R, C, LFE, Ls, Rs]`
//! - `Surround71` (8): `[L, R, C, LFE, Ls, Rs, Lrs, Rrs]`
//! - `Bed714` (12): `[L, R, C, LFE, Ls, Rs, Lrs, Rrs, Ltf, Rtf, Ltr, Rtr]`
//!
//! Downmix coefficients follow **ITU-R BS.775-3** (5.1 → Stereo/Mono, Table 1)
//! and **ITU-R BS.2051-3** (7.1 / 7.1.4 → 5.1 / Stereo fold-down):
//! - Front `L/R`: `1.0` (`0 dB`)
//! - Center `C`: `1 / sqrt(2) = 0.70710678` (`-3.01 dB` into both `L` and `R`)
//! - Side/Rear surrounds `Ls/Rs`, `Lrs/Rrs`: `1 / sqrt(2)` (`-3.01 dB` into same-side)
//! - Top-front heights `Ltf/Rtf`: `1 / sqrt(2)` (`-3.01 dB` into front `L/R`)
//! - Top-rear heights `Ltr/Rtr`: `1 / sqrt(2)` into rear/side surround (`0.5` = `-6.02 dB` into stereo `L/R`)
//! - `LFE`: excluded (`0.0`) on stereo/mono downmixes by default per ITU-R BS.775-3 §3.2,
//!   or optionally folded with explicit attenuation via [`LfeDownmixPolicy`].
//! - **No fake surround synthesis**: up-placing `Stereo` into `5.1`, `7.1`, or
//!   `7.1.4` places `L` and `R` strictly into indices `0` and `1` at `1.0` with
//!   exact `0.0` on center, LFE, surrounds, and heights.

use std::f64::consts::FRAC_1_SQRT_2;

use crate::gain::{db_to_linear_f64, flush_denormal, sanitize_sample};
use crate::handoff::{PlanConsumer, TransitionState};
use crate::mixer::{
    CrossfadeError, CrossfadeMixer, IncomingSlice, MixBlockResult, MixerConfig, PlanarView,
    PlanarViewMut,
};
use crate::MAX_CHANNELS;

const SPATIAL_CHUNK_FRAMES: usize = 128;

/// Standard channel-based audio bed layouts (`1..=16` channels).
/// Object-based formats (e.g., Dolby Atmos metadata) are explicitly out of scope.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum ChannelLayout {
    Mono,
    Stereo,
    Quad,
    Surround51,
    Surround71,
    Bed714,
    /// Generic non-standard channel bed (`1..=16` channels).
    Custom(usize),
}

impl ChannelLayout {
    /// Number of planar channels in this layout (clamped to `1..=MAX_CHANNELS`).
    #[inline]
    pub const fn channels(self) -> usize {
        match self {
            Self::Mono => 1,
            Self::Stereo => 2,
            Self::Quad => 4,
            Self::Surround51 => 6,
            Self::Surround71 => 8,
            Self::Bed714 => 12,
            Self::Custom(n) => {
                if n == 0 {
                    1
                } else if n > MAX_CHANNELS {
                    MAX_CHANNELS
                } else {
                    n
                }
            }
        }
    }

    /// 0-based LFE channel index if this layout includes a dedicated LFE channel.
    #[inline]
    pub const fn lfe_channel_index(self) -> Option<usize> {
        match self {
            Self::Surround51 | Self::Surround71 | Self::Bed714 => Some(3),
            Self::Mono | Self::Stereo | Self::Quad | Self::Custom(_) => None,
        }
    }

    /// Deterministic richness rank for standard layouts (`Mono < Stereo < Quad < 5.1 < 7.1 < 7.1.4`).
    #[inline]
    const fn rank(self) -> usize {
        match self {
            Self::Mono => 1,
            Self::Stereo => 2,
            Self::Quad => 4,
            Self::Surround51 => 6,
            Self::Surround71 => 8,
            Self::Bed714 => 12,
            Self::Custom(n) => n,
        }
    }
}

/// Deterministic selection of a common mixing bus layout given outgoing track A,
/// incoming track B, and the active output sink's maximum supported layout.
///
/// Strategy:
/// 1. Pick the superset bed of `layout_a` and `layout_b` so neither track drops
///    native spatial channels when the sink supports them (e.g., `Stereo + 5.1 -> 5.1`,
///    where Stereo sits strictly in `L/R` and 5.1 stays untouched).
/// 2. Clamp to `output_cap` so the mixer never outputs more channels than the
///    downstream sink / Android `Spatializer` accepts.
pub fn select_common_layout(
    layout_a: ChannelLayout,
    layout_b: ChannelLayout,
    output_cap: ChannelLayout,
) -> ChannelLayout {
    if layout_a == layout_b && layout_a.rank() <= output_cap.rank() {
        return layout_a;
    }

    let superset = if layout_a.rank() >= layout_b.rank() {
        layout_a
    } else {
        layout_b
    };

    if superset.rank() <= output_cap.rank() {
        superset
    } else {
        output_cap
    }
}

/// How the LFE channel is treated when downmixing a surround bed (`5.1`, `7.1`, `7.1.4`)
/// into a layout without a dedicated LFE channel (`Stereo`, `Quad`, `Mono`).
#[derive(Debug, Clone, Copy, PartialEq, Default)]
pub enum LfeDownmixPolicy {
    /// Exclude LFE (`0.0`) per ITU-R BS.775-3 §3.2 recommendation (default).
    #[default]
    Exclude,
    /// Fold LFE into front `L/R` (or `Mono`) attenuated by `gain_db` (clamped to `-24..=0 dB`).
    /// For stereo, each channel receives `gain_lin / sqrt(2)` so total LFE power matches `gain_db`.
    IncludeAttenuatedDb(f32),
}

/// Inline, allocation-free, `Copy` channel remix matrix (`out_channels x in_channels`).
///
/// Row `o`, column `i` stores the linear gain applied from input plane `i` to output plane `o`.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct MixMatrix {
    in_channels: usize,
    out_channels: usize,
    is_identity: bool,
    coeffs: [[f32; MAX_CHANNELS]; MAX_CHANNELS],
}

impl MixMatrix {
    /// Creates an exact identity pass-through matrix for `channels` (`1..=16`).
    pub fn identity(channels: usize) -> Self {
        let ch = channels.clamp(1, MAX_CHANNELS);
        let mut coeffs = [[0.0_f32; MAX_CHANNELS]; MAX_CHANNELS];
        for (idx, row) in coeffs.iter_mut().enumerate().take(ch) {
            if let Some(cell) = row.get_mut(idx) {
                *cell = 1.0;
            }
        }
        Self {
            in_channels: ch,
            out_channels: ch,
            is_identity: true,
            coeffs,
        }
    }

    #[inline]
    pub const fn in_channels(&self) -> usize {
        self.in_channels
    }

    #[inline]
    pub const fn out_channels(&self) -> usize {
        self.out_channels
    }

    #[inline]
    pub const fn is_identity(&self) -> bool {
        self.is_identity
    }

    /// Reads matrix entry `(out_ch, in_ch)` (`0.0` if out of bounds).
    #[inline]
    pub fn coeff(&self, out_ch: usize, in_ch: usize) -> f32 {
        self.coeffs
            .get(out_ch)
            .and_then(|row| row.get(in_ch))
            .copied()
            .unwrap_or(0.0)
    }

    #[inline]
    fn set(&mut self, out_ch: usize, in_ch: usize, value: f32) {
        if let Some(cell) = self.coeffs.get_mut(out_ch).and_then(|r| r.get_mut(in_ch)) {
            *cell = value;
        }
    }

    /// Applies this matrix to planar `src` writing into planar `dst`.
    ///
    /// Strictly real-time safe: zero heap allocations, zero locks, zero slice indexing,
    /// sanitizes NaN/Inf, flushes denormals, and skips all zero coefficients.
    /// Returns the count of non-finite input samples sanitized.
    pub fn apply_planar(
        &self,
        src: PlanarView<'_>,
        dst: &mut PlanarViewMut<'_, '_>,
    ) -> Result<u64, CrossfadeError> {
        if src.channels() != self.in_channels {
            return Err(CrossfadeError::ChannelCountMismatch {
                outgoing: src.channels(),
                output: self.in_channels,
            });
        }
        if dst.channels() != self.out_channels {
            return Err(CrossfadeError::ChannelCountMismatch {
                outgoing: self.out_channels,
                output: dst.channels(),
            });
        }
        if src.frames() != dst.frames() {
            return Err(CrossfadeError::FrameCountMismatch {
                outgoing: src.frames(),
                output: dst.frames(),
            });
        }

        let mut sanitized = 0_u64;
        if self.is_identity {
            for (dst_ch, src_ch) in dst.planes_mut().iter_mut().zip(src.planes().iter()) {
                for (d, &s) in dst_ch.iter_mut().zip(src_ch.iter()) {
                    let (clean, bad) = sanitize_sample(s);
                    if bad {
                        sanitized += 1;
                    }
                    *d = clean;
                }
            }
            return Ok(sanitized);
        }

        for (dst_ch, row) in dst.planes_mut().iter_mut().zip(self.coeffs.iter()) {
            dst_ch.fill(0.0);
            for (src_ch, &gain) in src.planes().iter().zip(row.iter()) {
                if gain.abs() <= 1e-7 {
                    continue;
                }
                for (d, &s) in dst_ch.iter_mut().zip(src_ch.iter()) {
                    let (clean, bad) = sanitize_sample(s);
                    if bad {
                        sanitized += 1;
                    }
                    *d = flush_denormal(*d + clean * gain);
                }
            }
        }
        Ok(sanitized)
    }
}

/// Builds a verified, deterministic up/downmix [`MixMatrix`] from `src` to `dst`.
///
/// - Identical layouts return exact identity (`is_identity == true`).
/// - Up-placement NEVER synthesizes fake surround or height cues:
///   - `Stereo -> 5.1/7.1/7.1.4`: `L->0`, `R->1` at `1.0`, all other channels `0.0`.
///   - `Mono -> Stereo`: `L = R = 1/sqrt(2)` (`-3.01 dB` equal-power phantom center).
///   - `Mono -> 5.1/7.1/7.1.4`: `C (index 2) = 1.0`, all other channels `0.0`.
/// - Downmixes use ITU-R BS.775-3 (`5.1 -> Stereo/Mono`) and ITU-R BS.2051-3
///   (`7.1 / 7.1.4 -> 5.1 / Stereo`) coefficients.
pub fn build_layout_matrix(
    src: ChannelLayout,
    dst: ChannelLayout,
    lfe_policy: LfeDownmixPolicy,
) -> MixMatrix {
    if src == dst {
        return MixMatrix::identity(src.channels());
    }

    let in_ch = src.channels();
    let out_ch = dst.channels();
    let mut m = MixMatrix {
        in_channels: in_ch,
        out_channels: out_ch,
        is_identity: false,
        coeffs: [[0.0_f32; MAX_CHANNELS]; MAX_CHANNELS],
    };

    let inv_sqrt2 = FRAC_1_SQRT_2 as f32;
    let lfe_stereo_gain = match lfe_policy {
        LfeDownmixPolicy::Exclude => 0.0_f32,
        LfeDownmixPolicy::IncludeAttenuatedDb(db) => {
            let safe_db = if db.is_finite() { db.clamp(-24.0, 0.0) } else { -10.0 };
            (db_to_linear_f64(f64::from(safe_db)) * FRAC_1_SQRT_2) as f32
        }
    };
    let lfe_mono_gain = match lfe_policy {
        LfeDownmixPolicy::Exclude => 0.0_f32,
        LfeDownmixPolicy::IncludeAttenuatedDb(db) => {
            let safe_db = if db.is_finite() { db.clamp(-24.0, 0.0) } else { -10.0 };
            db_to_linear_f64(f64::from(safe_db)) as f32
        }
    };

    match (src, dst) {
        // === UP-PLACEMENT (zero fake surround synthesis) ===
        (ChannelLayout::Mono, ChannelLayout::Stereo | ChannelLayout::Quad) => {
            m.set(0, 0, inv_sqrt2);
            m.set(1, 0, inv_sqrt2);
        }
        (
            ChannelLayout::Mono,
            ChannelLayout::Surround51 | ChannelLayout::Surround71 | ChannelLayout::Bed714,
        ) => {
            // Discrete center speaker (index 2) at unity; all other channels remain exact 0.0.
            m.set(2, 0, 1.0);
        }
        (
            ChannelLayout::Stereo,
            ChannelLayout::Quad
            | ChannelLayout::Surround51
            | ChannelLayout::Surround71
            | ChannelLayout::Bed714,
        ) => {
            // Strictly L/R only (indices 0 and 1); never synthesize fake center/surround/heights.
            m.set(0, 0, 1.0);
            m.set(1, 1, 1.0);
        }
        (
            ChannelLayout::Quad,
            ChannelLayout::Surround51 | ChannelLayout::Surround71 | ChannelLayout::Bed714,
        ) => {
            // Quad [L, R, Ls, Rs] -> [L=0, R=1, Ls=4, Rs=5].
            m.set(0, 0, 1.0);
            m.set(1, 1, 1.0);
            m.set(4, 2, 1.0);
            m.set(5, 3, 1.0);
        }
        (ChannelLayout::Surround51, ChannelLayout::Surround71 | ChannelLayout::Bed714) => {
            // 5.1 [0..6] maps 1:1; rear surrounds and heights stay exact 0.0.
            for ch in 0..6 {
                m.set(ch, ch, 1.0);
            }
        }
        (ChannelLayout::Surround71, ChannelLayout::Bed714) => {
            // 7.1 [0..8] maps 1:1; height channels [8..12] stay exact 0.0.
            for ch in 0..8 {
                m.set(ch, ch, 1.0);
            }
        }

        // === DOWNMIX TO STEREO (ITU-R BS.775-3 & ITU-R BS.2051-3) ===
        (ChannelLayout::Quad, ChannelLayout::Stereo) => {
            m.set(0, 0, 1.0);
            m.set(0, 2, inv_sqrt2);
            m.set(1, 1, 1.0);
            m.set(1, 3, inv_sqrt2);
        }
        (ChannelLayout::Surround51, ChannelLayout::Stereo) => {
            // ITU-R BS.775-3 Table 1: Lo = L + 0.7071*C + 0.7071*Ls (+ optional LFE)
            m.set(0, 0, 1.0);
            m.set(0, 2, inv_sqrt2);
            m.set(0, 3, lfe_stereo_gain);
            m.set(0, 4, inv_sqrt2);

            m.set(1, 1, 1.0);
            m.set(1, 2, inv_sqrt2);
            m.set(1, 3, lfe_stereo_gain);
            m.set(1, 5, inv_sqrt2);
        }
        (ChannelLayout::Surround71, ChannelLayout::Stereo) => {
            // ITU-R BS.2051-3 7.1 -> Stereo: L + 0.7071*(C + Ls + Lrs)
            m.set(0, 0, 1.0);
            m.set(0, 2, inv_sqrt2);
            m.set(0, 3, lfe_stereo_gain);
            m.set(0, 4, inv_sqrt2);
            m.set(0, 6, inv_sqrt2);

            m.set(1, 1, 1.0);
            m.set(1, 2, inv_sqrt2);
            m.set(1, 3, lfe_stereo_gain);
            m.set(1, 5, inv_sqrt2);
            m.set(1, 7, inv_sqrt2);
        }
        (ChannelLayout::Bed714, ChannelLayout::Stereo) => {
            // ITU-R BS.2051-3 7.1.4 -> Stereo:
            // L + 0.7071*(C + Ls + Lrs + Ltf) + 0.5*Ltr
            m.set(0, 0, 1.0);
            m.set(0, 2, inv_sqrt2);
            m.set(0, 3, lfe_stereo_gain);
            m.set(0, 4, inv_sqrt2);
            m.set(0, 6, inv_sqrt2);
            m.set(0, 8, inv_sqrt2);
            m.set(0, 10, 0.5);

            m.set(1, 1, 1.0);
            m.set(1, 2, inv_sqrt2);
            m.set(1, 3, lfe_stereo_gain);
            m.set(1, 5, inv_sqrt2);
            m.set(1, 7, inv_sqrt2);
            m.set(1, 9, inv_sqrt2);
            m.set(1, 11, 0.5);
        }

        // === MULTICHANNEL FOLD-DOWNS (ITU-R BS.2051-3) ===
        (ChannelLayout::Surround71, ChannelLayout::Surround51) => {
            // L, R, C, LFE pass through; rear surrounds fold into Ls/Rs at -3.01 dB.
            for ch in 0..4 {
                m.set(ch, ch, 1.0);
            }
            m.set(4, 4, 1.0);
            m.set(4, 6, inv_sqrt2);
            m.set(5, 5, 1.0);
            m.set(5, 7, inv_sqrt2);
        }
        (ChannelLayout::Bed714, ChannelLayout::Surround71) => {
            // Ltf/Rtf fold into L/R at -3.01 dB; Ltr/Rtr fold into Lrs/Rrs at -3.01 dB.
            for ch in 0..8 {
                m.set(ch, ch, 1.0);
            }
            m.set(0, 8, inv_sqrt2);
            m.set(1, 9, inv_sqrt2);
            m.set(6, 10, inv_sqrt2);
            m.set(7, 11, inv_sqrt2);
        }
        (ChannelLayout::Bed714, ChannelLayout::Surround51) => {
            // Cascaded 7.1.4 -> 7.1 -> 5.1:
            // L' = L + 0.7071*Ltf, R' = R + 0.7071*Rtf, C, LFE pass through,
            // Ls' = Ls + 0.7071*Lrs + 0.5*Ltr, Rs' = Rs + 0.7071*Rrs + 0.5*Rtr.
            m.set(0, 0, 1.0);
            m.set(0, 8, inv_sqrt2);
            m.set(1, 1, 1.0);
            m.set(1, 9, inv_sqrt2);
            m.set(2, 2, 1.0);
            m.set(3, 3, 1.0);
            m.set(4, 4, 1.0);
            m.set(4, 6, inv_sqrt2);
            m.set(4, 10, 0.5);
            m.set(5, 5, 1.0);
            m.set(5, 7, inv_sqrt2);
            m.set(5, 11, 0.5);
        }
        (
            ChannelLayout::Surround51 | ChannelLayout::Surround71 | ChannelLayout::Bed714,
            ChannelLayout::Quad,
        ) => {
            // Fold C into L/R at -3.01 dB; preserve Ls/Rs and fold rear/heights cleanly.
            m.set(0, 0, 1.0);
            m.set(0, 2, inv_sqrt2);
            m.set(0, 3, lfe_stereo_gain);
            m.set(1, 1, 1.0);
            m.set(1, 2, inv_sqrt2);
            m.set(1, 3, lfe_stereo_gain);
            m.set(2, 4, 1.0);
            m.set(3, 5, 1.0);
            if matches!(src, ChannelLayout::Surround71 | ChannelLayout::Bed714) {
                m.set(2, 6, inv_sqrt2);
                m.set(3, 7, inv_sqrt2);
            }
            if matches!(src, ChannelLayout::Bed714) {
                m.set(0, 8, inv_sqrt2);
                m.set(1, 9, inv_sqrt2);
                m.set(2, 10, inv_sqrt2);
                m.set(3, 11, inv_sqrt2);
            }
        }

        // === DOWNMIX TO MONO ===
        (ChannelLayout::Stereo, ChannelLayout::Mono) => {
            // ITU-R BS.775-3 / EBU R128 -6.02 dB sum avoids +3 dB clip on correlated mono.
            m.set(0, 0, 0.5);
            m.set(0, 1, 0.5);
        }
        (ChannelLayout::Quad, ChannelLayout::Mono) => {
            m.set(0, 0, 0.5);
            m.set(0, 1, 0.5);
            m.set(0, 2, 0.5 * inv_sqrt2);
            m.set(0, 3, 0.5 * inv_sqrt2);
        }
        (ChannelLayout::Surround51, ChannelLayout::Mono) => {
            m.set(0, 0, 0.5);
            m.set(0, 1, 0.5);
            m.set(0, 2, inv_sqrt2);
            m.set(0, 3, lfe_mono_gain);
            m.set(0, 4, 0.5 * inv_sqrt2);
            m.set(0, 5, 0.5 * inv_sqrt2);
        }
        (ChannelLayout::Surround71, ChannelLayout::Mono) => {
            m.set(0, 0, 0.5);
            m.set(0, 1, 0.5);
            m.set(0, 2, inv_sqrt2);
            m.set(0, 3, lfe_mono_gain);
            m.set(0, 4, 0.5 * inv_sqrt2);
            m.set(0, 5, 0.5 * inv_sqrt2);
            m.set(0, 6, 0.5 * inv_sqrt2);
            m.set(0, 7, 0.5 * inv_sqrt2);
        }
        (ChannelLayout::Bed714, ChannelLayout::Mono) => {
            m.set(0, 0, 0.5);
            m.set(0, 1, 0.5);
            m.set(0, 2, inv_sqrt2);
            m.set(0, 3, lfe_mono_gain);
            m.set(0, 4, 0.5 * inv_sqrt2);
            m.set(0, 5, 0.5 * inv_sqrt2);
            m.set(0, 6, 0.5 * inv_sqrt2);
            m.set(0, 7, 0.5 * inv_sqrt2);
            m.set(0, 8, 0.5 * inv_sqrt2);
            m.set(0, 9, 0.5 * inv_sqrt2);
            m.set(0, 10, 0.25);
            m.set(0, 11, 0.25);
        }

        // === CUSTOM FALLBACK (safe 1:1 channel copy / zero-pad) ===
        _ => {
            let shared = in_ch.min(out_ch);
            for ch in 0..shared {
                m.set(ch, ch, 1.0);
            }
        }
    }

    m
}

/// Measured inter-channel correlation and M/S stereo width of a stereo boundary slice.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct StereoWidthEstimate {
    /// Pearson correlation `r in [-1.0, 1.0]` (`+1.0` = mono, `0.0` = uncorrelated, `-1.0` = inverted).
    pub correlation: f32,
    /// Normalized side-energy fraction `w = E_S / (E_M + E_S) in [0.0, 1.0]` (`0.0` = mono, `0.5` = wide).
    pub width: f32,
    /// True if signal had enough energy (`> -70 dBFS`) for a reliable measurement.
    pub valid: bool,
}

impl Default for StereoWidthEstimate {
    fn default() -> Self {
        Self {
            correlation: 0.0,
            width: 0.5,
            valid: false,
        }
    }
}

/// Measures stereo width and inter-channel correlation on a stereo slice (e.g., A's tail or B's head).
///
/// Uses unitary Mid/Side (`M = (L+R)/sqrt(2)`, `S = (L-R)/sqrt(2)`), so `E_M + E_S == E_L + E_R`.
pub fn measure_stereo_width(left: &[f32], right: &[f32]) -> StereoWidthEstimate {
    let n = left.len().min(right.len());
    if n == 0 {
        return StereoWidthEstimate::default();
    }

    let mut sum_ll = 0.0_f64;
    let mut sum_rr = 0.0_f64;
    let mut sum_lr = 0.0_f64;
    let mut sum_mm = 0.0_f64;
    let mut sum_ss = 0.0_f64;

    for (&l_raw, &r_raw) in left.iter().zip(right.iter()) {
        let (l_clean, _) = sanitize_sample(l_raw);
        let (r_clean, _) = sanitize_sample(r_raw);
        let l = f64::from(l_clean);
        let r = f64::from(r_clean);
        sum_ll += l * l;
        sum_rr += r * r;
        sum_lr += l * r;
        let m = (l + r) * FRAC_1_SQRT_2;
        let s = (l - r) * FRAC_1_SQRT_2;
        sum_mm += m * m;
        sum_ss += s * s;
    }

    let total_e = sum_mm + sum_ss;
    let mean_power = total_e / ((2 * n) as f64);
    if mean_power < 1e-7 {
        return StereoWidthEstimate::default();
    }

    let denom = (sum_ll * sum_rr).sqrt();
    let correlation = if denom > 1e-12 {
        (sum_lr / denom).clamp(-1.0, 1.0)
    } else {
        0.0
    };
    let width = (sum_ss / total_e).clamp(0.0, 1.0);

    StereoWidthEstimate {
        correlation: correlation as f32,
        width: width as f32,
        valid: true,
    }
}

/// Optional stereo-width continuity configuration (off by default).
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct StereoWidthConfig {
    /// Disabled by default so stereo image stays unaltered unless explicitly enabled.
    pub enabled: bool,
    /// Maximum side-signal gain scaling factor (default `1.35`, clamped to `1.0..=1.6`).
    pub max_side_boost: f32,
    /// Minimum side-signal gain scaling factor (default `0.60`, clamped to `0.35..=1.0`).
    pub min_side_cut: f32,
}

impl Default for StereoWidthConfig {
    fn default() -> Self {
        Self {
            enabled: false,
            max_side_boost: 1.35,
            min_side_cut: 0.60,
        }
    }
}

/// Evaluates smooth per-track M/S side-channel gains `(side_gain_a, side_gain_b)` at
/// transition progress `p in [0, 1]`.
///
/// Guarantees exact unity endpoints:
/// - At `p <= 0.0`: `side_gain_a == 1.0` (Track A native stereo cues untouched).
/// - At `p >= 1.0`: `side_gain_b == 1.0` (Track B native stereo cues untouched).
#[inline]
pub fn eval_stereo_width_side_gains(
    cfg: StereoWidthConfig,
    est_a: StereoWidthEstimate,
    est_b: StereoWidthEstimate,
    progress_p: f64,
) -> (f32, f32) {
    if !cfg.enabled || !est_a.valid || !est_b.valid {
        return (1.0, 1.0);
    }
    let p = progress_p.clamp(0.0, 1.0);
    if p <= 0.0 || p >= 1.0 {
        return (1.0, 1.0);
    }

    let min_cut = cfg.min_side_cut.clamp(0.35, 1.0);
    let max_boost = cfg.max_side_boost.clamp(1.0, 1.6);

    // Avoid blowing up side noise on nearly pure mono tracks (`width < 0.03`).
    let wa = f64::from(est_a.width).clamp(0.03, 0.95);
    let wb = f64::from(est_b.width).clamp(0.03, 0.95);
    let w_target = wa + (wb - wa) * p;

    let raw_ga = (w_target / wa).sqrt().clamp(f64::from(min_cut), f64::from(max_boost));
    let raw_gb = (w_target / wb).sqrt().clamp(f64::from(min_cut), f64::from(max_boost));

    // Smooth cosine envelope tapering to exact 1.0 at p=0 (for A) and p=1 (for B).
    let ga = 1.0 + (raw_ga - 1.0) * p;
    let gb = 1.0 + (raw_gb - 1.0) * (1.0 - p);

    (ga as f32, gb as f32)
}

/// Applies M/S side gain in-place on a stereo pair (`L, R`), preserving Mid exactly.
/// When `side_gain == 1.0`, this is an exact identity no-op.
#[inline]
pub fn apply_mid_side_gain_in_place(left: &mut [f32], right: &mut [f32], side_gain: f32) {
    if (side_gain - 1.0).abs() <= 1e-6 || !side_gain.is_finite() {
        return;
    }
    for (l, r) in left.iter_mut().zip(right.iter_mut()) {
        let (lv, _) = sanitize_sample(*l);
        let (rv, _) = sanitize_sample(*r);
        let mid = 0.5 * (lv + rv);
        let side = 0.5 * (lv - rv) * side_gain;
        let (l_out, _) = sanitize_sample(mid + side);
        let (r_out, _) = sanitize_sample(mid - side);
        *l = l_out;
        *r = r_out;
    }
}

/// Determines whether Cadence hands the native multichannel bed directly to the
/// platform spatializer or invokes an internal software virtualizer post-mix.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum SpatialOutputMode {
    /// Platform renders spatial audio downstream (e.g., Android `Spatializer` API 32+
    /// or hardware multichannel sink). Deliver the mixed native bed untouched and
    /// **never** pre-virtualize.
    #[default]
    PlatformNativeBed,
    /// App runs one stateful software spatializer/virtualizer ONCE on the mixed bus.
    SoftwareVirtualizer,
}

/// Single-instance post-mix spatial audio renderer (HRTF virtualizer, head-tracker,
/// or room reverb).
///
/// Implementations MUST be real-time safe (no allocations, locks, or panics inside
/// [`Self::process_in_place`]) and MUST maintain continuous state across track
/// transitions so HRTF filters and reverb tails never reset or glitch.
pub trait SpatialRenderer {
    /// Processes the already-crossfaded common bus in-place.
    fn process_in_place(&mut self, bus: &mut PlanarViewMut<'_, '_>);
}

/// Default no-op spatial renderer used when the platform spatializer handles rendering.
#[derive(Debug, Clone, Copy, Default)]
pub struct NoOpSpatialRenderer;

impl SpatialRenderer for NoOpSpatialRenderer {
    #[inline]
    fn process_in_place(&mut self, _bus: &mut PlanarViewMut<'_, '_>) {}
}

/// End-to-end real-time spatial crossfade pipeline enforcing R4 ordering:
///
/// `Track A -> MixMatrix_A ─┐`
/// `                        ├─> CrossfadeMixer (common bed) -> [Optional SpatialRenderer]`
/// `Track B -> MixMatrix_B ─┘`
///
/// Guarantees zero heap allocations in [`Self::process_planar`] for any block size
/// `1..=8192` and any channel count `1..=16`.
pub struct SpatialCrossfadePipeline<R: SpatialRenderer = NoOpSpatialRenderer> {
    sample_rate_hz: u32,
    common_layout: ChannelLayout,
    layout_out: ChannelLayout,
    layout_in: ChannelLayout,
    matrix_out: MixMatrix,
    matrix_in: MixMatrix,
    lfe_downmix: LfeDownmixPolicy,
    width_config: StereoWidthConfig,
    width_out: StereoWidthEstimate,
    width_in: StereoWidthEstimate,
    output_mode: SpatialOutputMode,
    mixer: CrossfadeMixer,
    renderer: R,
    scratch_a: [[f32; SPATIAL_CHUNK_FRAMES]; MAX_CHANNELS],
    scratch_b: [[f32; SPATIAL_CHUNK_FRAMES]; MAX_CHANNELS],
}

impl<R: SpatialRenderer> SpatialCrossfadePipeline<R> {
    /// Creates a new spatial crossfade pipeline configured for `common_layout`.
    pub fn new(
        sample_rate_hz: u32,
        common_layout: ChannelLayout,
        output_mode: SpatialOutputMode,
        lfe_downmix: LfeDownmixPolicy,
        renderer: R,
    ) -> Result<Self, CrossfadeError> {
        let mut mixer_cfg = MixerConfig::new(sample_rate_hz, common_layout.channels())?;
        mixer_cfg.lfe_channel_index = common_layout.lfe_channel_index();
        let mixer = CrossfadeMixer::new(mixer_cfg)?;

        Ok(Self {
            sample_rate_hz,
            common_layout,
            layout_out: common_layout,
            layout_in: common_layout,
            matrix_out: MixMatrix::identity(common_layout.channels()),
            matrix_in: MixMatrix::identity(common_layout.channels()),
            lfe_downmix,
            width_config: StereoWidthConfig::default(),
            width_out: StereoWidthEstimate::default(),
            width_in: StereoWidthEstimate::default(),
            output_mode,
            mixer,
            renderer,
            scratch_a: [[0.0_f32; SPATIAL_CHUNK_FRAMES]; MAX_CHANNELS],
            scratch_b: [[0.0_f32; SPATIAL_CHUNK_FRAMES]; MAX_CHANNELS],
        })
    }

    /// Updates input track layouts (and optionally common bus layout) without
    /// resetting the downstream `SpatialRenderer` state. Zero heap allocations.
    pub fn set_track_layouts(
        &mut self,
        layout_out: ChannelLayout,
        layout_in: ChannelLayout,
        output_cap: ChannelLayout,
    ) -> Result<ChannelLayout, CrossfadeError> {
        let new_common = select_common_layout(layout_out, layout_in, output_cap);
        if new_common != self.common_layout {
            let mut cfg = MixerConfig::new(self.sample_rate_hz, new_common.channels())?;
            cfg.lfe_channel_index = new_common.lfe_channel_index();
            self.mixer.reconfigure(cfg)?;
            self.common_layout = new_common;
        }
        self.layout_out = layout_out;
        self.layout_in = layout_in;
        self.matrix_out = build_layout_matrix(layout_out, self.common_layout, self.lfe_downmix);
        self.matrix_in = build_layout_matrix(layout_in, self.common_layout, self.lfe_downmix);
        Ok(self.common_layout)
    }

    /// Reconfigures sample rate and common layout cleanly (e.g., audio route change).
    pub fn reconfigure_bus(
        &mut self,
        sample_rate_hz: u32,
        common_layout: ChannelLayout,
        output_mode: SpatialOutputMode,
    ) -> Result<(), CrossfadeError> {
        let mut cfg = MixerConfig::new(sample_rate_hz, common_layout.channels())?;
        cfg.lfe_channel_index = common_layout.lfe_channel_index();
        self.mixer.reconfigure(cfg)?;
        self.sample_rate_hz = sample_rate_hz;
        self.common_layout = common_layout;
        self.output_mode = output_mode;
        self.matrix_out = build_layout_matrix(self.layout_out, common_layout, self.lfe_downmix);
        self.matrix_in = build_layout_matrix(self.layout_in, common_layout, self.lfe_downmix);
        Ok(())
    }

    /// Configures optional stereo-width continuity and boundary width estimates.
    pub fn set_stereo_width_continuity(
        &mut self,
        config: StereoWidthConfig,
        est_out: StereoWidthEstimate,
        est_in: StereoWidthEstimate,
    ) {
        self.width_config = config;
        self.width_out = est_out;
        self.width_in = est_in;
    }

    #[inline]
    pub const fn sample_rate_hz(&self) -> u32 {
        self.sample_rate_hz
    }

    #[inline]
    pub fn set_output_mode(&mut self, mode: SpatialOutputMode) {
        self.output_mode = mode;
    }

    #[inline]
    pub const fn output_mode(&self) -> SpatialOutputMode {
        self.output_mode
    }

    #[inline]
    pub const fn common_layout(&self) -> ChannelLayout {
        self.common_layout
    }

    #[inline]
    pub fn mixer(&self) -> &CrossfadeMixer {
        &self.mixer
    }

    #[inline]
    pub fn mixer_mut(&mut self) -> &mut CrossfadeMixer {
        &mut self.mixer
    }

    #[inline]
    pub fn renderer(&self) -> &R {
        &self.renderer
    }

    #[inline]
    pub fn renderer_mut(&mut self) -> &mut R {
        &mut self.renderer
    }

    /// Processes one audio callback block:
    /// 1. Adapts outgoing Track A (`layout_out`) and optional incoming Track B (`layout_in`)
    ///    into `common_layout` using preallocated inline scratch buffers.
    /// 2. Optionally applies endpoint-exact stereo-width continuity (if enabled on `Stereo`).
    /// 3. Runs [`CrossfadeMixer::process_planar`] at `common_layout`.
    /// 4. If `output_mode == SpatialOutputMode::SoftwareVirtualizer`, runs `renderer` ONCE
    ///    on the mixed output bus without ever resetting its state across transitions.
    pub fn process_planar(
        &mut self,
        outgoing: PlanarView<'_>,
        incoming: Option<IncomingSlice<'_>>,
        output: &mut PlanarViewMut<'_, '_>,
        consumer: Option<&PlanConsumer>,
    ) -> Result<MixBlockResult, CrossfadeError> {
        let common_ch = self.common_layout.channels();
        if outgoing.channels() != self.layout_out.channels() {
            return Err(CrossfadeError::ChannelCountMismatch {
                outgoing: outgoing.channels(),
                output: self.layout_out.channels(),
            });
        }
        if output.channels() != common_ch {
            return Err(CrossfadeError::ChannelCountMismatch {
                outgoing: common_ch,
                output: output.channels(),
            });
        }
        let total_frames = outgoing.frames();
        if output.frames() != total_frames {
            return Err(CrossfadeError::FrameCountMismatch {
                outgoing: total_frames,
                output: output.frames(),
            });
        }
        if let Some(inc) = incoming {
            if inc.audio.channels() != self.layout_in.channels() {
                return Err(CrossfadeError::IncomingChannelMismatch {
                    incoming: inc.audio.channels(),
                    output: self.layout_in.channels(),
                });
            }
            if inc.audio.frames() < total_frames {
                return Err(CrossfadeError::IncomingFrameMismatch {
                    incoming: inc.audio.frames(),
                    expected: total_frames,
                });
            }
        }

        let block_demand = self.mixer.incoming_frames_needed(total_frames);
        let valid_block_in_end = incoming.map_or(0, |inc| {
            block_demand
                .block_offset
                .saturating_add(inc.available_frames)
                .min(total_frames)
        });

        let mut agg_result = MixBlockResult {
            state: self.mixer.state(),
            frames_processed: 0,
            fade_started_in_block: false,
            fade_completed_in_block: false,
            incoming_underrun_detected: false,
            non_finite_sanitized: 0,
        };
        let mut matrix_sanitized_total = 0_u64;

        let mut offset: usize = 0;
        while offset < total_frames {
            let chunk = (total_frames - offset).min(SPATIAL_CHUNK_FRAMES);

            // 1. Project outgoing chunk into scratch_a[0..common_ch][0..chunk].
            {
                let mut src_a_refs: [&[f32]; MAX_CHANNELS] = [&[]; MAX_CHANNELS];
                let out_in_ch = outgoing.channels();
                for (slot, plane) in src_a_refs
                    .iter_mut()
                    .zip(outgoing.planes().iter())
                    .take(out_in_ch)
                {
                    if let Some(sub) = plane.get(offset..offset + chunk) {
                        *slot = sub;
                    }
                }
                let src_a_view = PlanarView::new(
                    src_a_refs
                        .get(..out_in_ch)
                        .ok_or(CrossfadeError::InvalidChannelCount(out_in_ch))?,
                )?;

                let mut dst_a_refs: [&mut [f32]; MAX_CHANNELS] =
                    std::array::from_fn(|_| <&mut [f32]>::default());
                for (slot, buf) in dst_a_refs
                    .iter_mut()
                    .zip(self.scratch_a.iter_mut())
                    .take(common_ch)
                {
                    if let Some(sub) = buf.get_mut(..chunk) {
                        *slot = sub;
                    }
                }
                let mut dst_a_view = PlanarViewMut::new(
                    dst_a_refs
                        .get_mut(..common_ch)
                        .ok_or(CrossfadeError::InvalidChannelCount(common_ch))?,
                )?;
                matrix_sanitized_total = matrix_sanitized_total
                    .saturating_add(self.matrix_out.apply_planar(src_a_view, &mut dst_a_view)?);
            }

            // 2. Project incoming chunk (if provided) into scratch_b[0..common_ch][0..chunk].
            let has_incoming = incoming.is_some();
            if let Some(inc) = incoming {
                let mut src_b_refs: [&[f32]; MAX_CHANNELS] = [&[]; MAX_CHANNELS];
                let in_ch = inc.audio.channels();
                for (slot, plane) in src_b_refs
                    .iter_mut()
                    .zip(inc.audio.planes().iter())
                    .take(in_ch)
                {
                    if let Some(sub) = plane.get(offset..offset + chunk) {
                        *slot = sub;
                    }
                }
                let src_b_view = PlanarView::new(
                    src_b_refs
                        .get(..in_ch)
                        .ok_or(CrossfadeError::InvalidChannelCount(in_ch))?,
                )?;

                let mut dst_b_refs: [&mut [f32]; MAX_CHANNELS] =
                    std::array::from_fn(|_| <&mut [f32]>::default());
                for (slot, buf) in dst_b_refs
                    .iter_mut()
                    .zip(self.scratch_b.iter_mut())
                    .take(common_ch)
                {
                    if let Some(sub) = buf.get_mut(..chunk) {
                        *slot = sub;
                    }
                }
                let mut dst_b_view = PlanarViewMut::new(
                    dst_b_refs
                        .get_mut(..common_ch)
                        .ok_or(CrossfadeError::InvalidChannelCount(common_ch))?,
                )?;
                matrix_sanitized_total = matrix_sanitized_total
                    .saturating_add(self.matrix_in.apply_planar(src_b_view, &mut dst_b_view)?);
            }

            let chunk_demand = self.mixer.incoming_frames_needed(chunk);
            let chunk_avail_in = if has_incoming && chunk_demand.frames_needed > 0 {
                let abs_in_start = offset.saturating_add(chunk_demand.block_offset);
                valid_block_in_end
                    .saturating_sub(abs_in_start)
                    .min(chunk_demand.frames_needed)
            } else {
                0
            };

            // 3. Optional stereo-width continuity (strictly on Stereo common bus, exact 1.0 at endpoints).
            if self.width_config.enabled
                && self.common_layout == ChannelLayout::Stereo
                && !self.mixer.is_paused()
            {
                let plan = self.mixer.active_plan();
                let state = self.mixer.state();
                if matches!(state, TransitionState::Armed | TransitionState::Fading)
                    && plan.len_frames > 1
                {
                    let cursor = self.mixer.cursor_out_frame();
                    let denom = (plan.len_frames - 1) as f64;
                    let (a_head, a_rest) = self.scratch_a.split_at_mut(1);
                    let (b_head, b_rest) = self.scratch_b.split_at_mut(1);
                    if let (
                        Some(al_full),
                        Some(ar_full),
                        Some(bl_full),
                        Some(br_full),
                    ) = (
                        a_head.first_mut().and_then(|p| p.get_mut(..chunk)),
                        a_rest.first_mut().and_then(|p| p.get_mut(..chunk)),
                        b_head.first_mut().and_then(|p| p.get_mut(..chunk)),
                        b_rest.first_mut().and_then(|p| p.get_mut(..chunk)),
                    ) {
                        for (i, ((al, ar), (bl, br))) in al_full
                            .iter_mut()
                            .zip(ar_full.iter_mut())
                            .zip(bl_full.iter_mut().zip(br_full.iter_mut()))
                            .enumerate()
                        {
                            let frame_abs = cursor.saturating_add(i as u64);
                            if frame_abs > plan.start_frame_out
                                && frame_abs < plan.start_frame_out.saturating_add(plan.len_frames - 1)
                            {
                                let p = ((frame_abs - plan.start_frame_out) as f64) / denom;
                                let (ga, gb) = eval_stereo_width_side_gains(
                                    self.width_config,
                                    self.width_out,
                                    self.width_in,
                                    p,
                                );
                                apply_mid_side_gain_in_place(
                                    std::slice::from_mut(al),
                                    std::slice::from_mut(ar),
                                    ga,
                                );
                                if has_incoming {
                                    apply_mid_side_gain_in_place(
                                        std::slice::from_mut(bl),
                                        std::slice::from_mut(br),
                                        gb,
                                    );
                                }
                            }
                        }
                    }
                }
            }

            // 4. Mix chunk into output[0..common_ch][offset..offset + chunk].
            let mut a_refs: [&[f32]; MAX_CHANNELS] = [&[]; MAX_CHANNELS];
            for (slot, buf) in a_refs.iter_mut().zip(self.scratch_a.iter()).take(common_ch) {
                if let Some(sub) = buf.get(..chunk) {
                    *slot = sub;
                }
            }
            let a_view = PlanarView::new(
                a_refs
                    .get(..common_ch)
                    .ok_or(CrossfadeError::InvalidChannelCount(common_ch))?,
            )?;

            let mut b_refs: [&[f32]; MAX_CHANNELS] = [&[]; MAX_CHANNELS];
            let inc_chunk = if has_incoming {
                for (slot, buf) in b_refs.iter_mut().zip(self.scratch_b.iter()).take(common_ch) {
                    if let Some(sub) = buf.get(..chunk) {
                        *slot = sub;
                    }
                }
                let b_view = PlanarView::new(
                    b_refs
                        .get(..common_ch)
                        .ok_or(CrossfadeError::InvalidChannelCount(common_ch))?,
                )?;
                Some(IncomingSlice {
                    audio: b_view,
                    available_frames: chunk_avail_in,
                })
            } else {
                None
            };

            let mut o_refs: [&mut [f32]; MAX_CHANNELS] =
                std::array::from_fn(|_| <&mut [f32]>::default());
            for (slot, plane) in o_refs
                .iter_mut()
                .zip(output.planes_mut().iter_mut())
                .take(common_ch)
            {
                if let Some(sub) = plane.get_mut(offset..offset + chunk) {
                    *slot = sub;
                }
            }
            let mut o_view = PlanarViewMut::new(
                o_refs
                    .get_mut(..common_ch)
                    .ok_or(CrossfadeError::InvalidChannelCount(common_ch))?,
            )?;

            let chunk_res = self
                .mixer
                .process_planar(a_view, inc_chunk, &mut o_view, consumer)?;
            agg_result.state = chunk_res.state;
            agg_result.frames_processed = agg_result
                .frames_processed
                .saturating_add(chunk_res.frames_processed);
            agg_result.fade_started_in_block |= chunk_res.fade_started_in_block;
            agg_result.fade_completed_in_block |= chunk_res.fade_completed_in_block;
            agg_result.incoming_underrun_detected |= chunk_res.incoming_underrun_detected;
            agg_result.non_finite_sanitized = agg_result
                .non_finite_sanitized
                .saturating_add(chunk_res.non_finite_sanitized);

            offset = offset.saturating_add(chunk);
        }

        if matrix_sanitized_total > 0 {
            agg_result.non_finite_sanitized = agg_result
                .non_finite_sanitized
                .saturating_add(matrix_sanitized_total);
            if let Some(c) = consumer {
                c.record_non_finite_sanitized(matrix_sanitized_total);
            }
        }

        // 5. Run single post-mix SpatialRenderer ONCE on the mixed bus (only in SoftwareVirtualizer mode).
        // When `PlatformNativeBed` is active (e.g., Android Spatializer API 32+), do NOT pre-virtualize.
        if self.output_mode == SpatialOutputMode::SoftwareVirtualizer {
            self.renderer.process_in_place(output);
        }

        Ok(agg_result)
    }
}
