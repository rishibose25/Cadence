//! Versioned data contracts (`TransitionHints`, `TransitionPlan`), loudness gain
//! calculation, and silence trimming helpers.

use serde::{Deserialize, Serialize};
use thiserror::Error;

use crate::{
    DEFAULT_FAST_SKIP_MS, DEFAULT_SILENCE_TRIM_DBFS, DEFAULT_TARGET_LUFS,
    DEFAULT_TRUE_PEAK_CEILING_DBTP, MAX_CROSSFADE_S, MAX_FAST_SKIP_MS, MIN_CROSSFADE_S,
    MIN_FAST_SKIP_MS,
};

/// Current supported JSON schema version for [`TransitionHints`].
pub const TRANSITION_HINTS_SCHEMA_VERSION: u32 = 1;

/// Minimum allowed pre-mix loudness gain in dB.
pub const MIN_LOUDNESS_GAIN_DB: f32 = -18.0;

/// Maximum allowed pre-mix loudness gain in dB.
pub const MAX_LOUDNESS_GAIN_DB: f32 = 12.0;

/// Errors returned when validating or deserializing transition contracts.
#[derive(Debug, Error, Clone, PartialEq)]
pub enum ContractError {
    #[error("unsupported TransitionHints schema_version {found}; expected {expected}")]
    UnsupportedSchemaVersion { found: u32, expected: u32 },
    #[error("invalid TransitionHints field `{field}`: {reason}")]
    InvalidField {
        field: &'static str,
        reason: &'static str,
    },
    #[error("JSON deserialization failed: {0}")]
    Json(String),
}

/// Crossfade gain law applied across progress `p in [0, 1]`.
///
/// Note: A "logarithmic" (dB-linear) fade (`g_dB(p) = -60 * (1 - p)`) is a
/// *different* law intended for solo track fade-to-silence. In an overlapping
/// crossfade it produces a deep center power dip (~-27 dB at `p = 0.5`) and does
/// **not** preserve power (`g_out^2 + g_in^2 << 1`). It is intentionally omitted
/// from crossfade laws here.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum CurveLaw {
    /// Default for uncorrelated material: `g_out(p) = cos(p * pi/2)`,
    /// `g_in(p) = sin(p * pi/2)`. Guarantees `g_out^2 + g_in^2 == 1` (0 dB
    /// constant power for uncorrelated signals, -3.01 dB each at `p = 0.5`).
    #[default]
    EqualPower,
    /// Linear amplitude law for identical or highly correlated material (e.g.,
    /// repeat-one loops, phase-locked stems, continuous-mix overlaps):
    /// `g_out(p) = 1 - p`, `g_in(p) = p`. Guarantees `g_out + g_in == 1`
    /// (0 dB constant sum for coherent signals, -6.02 dB each at `p = 0.5`).
    EqualGain,
    /// -4.5 dB center compromise law for unknown inter-track correlation:
    /// `g_out(p) = cos(p * pi/2)^1.5`, `g_in(p) = sin(p * pi/2)^1.5`.
    /// At `p = 0.5`, each track is `2^(-0.75) ~= 0.5946` (-4.515 dB), bounding
    /// worst-case midpoint error to +/-1.505 dB across both correlated (+1.51 dB)
    /// and uncorrelated (-1.51 dB) extremes.
    Compromise45Db,
}

impl CurveLaw {
    #[inline]
    pub const fn to_u8(self) -> u8 {
        match self {
            Self::EqualPower => 0,
            Self::EqualGain => 1,
            Self::Compromise45Db => 2,
        }
    }

    #[inline]
    pub const fn from_u8(raw: u8) -> Self {
        match raw {
            1 => Self::EqualGain,
            2 => Self::Compromise45Db,
            _ => Self::EqualPower,
        }
    }
}

/// How the LFE channel (channel index 3 in 5.1 / 7.1.4 layouts) is treated
/// during a crossfade overlap.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum LfePolicy {
    /// Apply the full-band crossfade curve (scalar track gain).
    #[default]
    FollowCurve,
    /// Apply the active low-band swap/delay envelope to LFE as well.
    FollowLowBand,
    /// Smoothly duck LFE to silence across the overlap window.
    MuteDuringOverlap,
}

impl LfePolicy {
    #[inline]
    pub const fn to_u8(self) -> u8 {
        match self {
            Self::FollowCurve => 0,
            Self::FollowLowBand => 1,
            Self::MuteDuringOverlap => 2,
        }
    }

    #[inline]
    pub const fn from_u8(raw: u8) -> Self {
        match raw {
            1 => Self::FollowLowBand,
            2 => Self::MuteDuringOverlap,
            _ => Self::FollowCurve,
        }
    }
}

/// Low-frequency band management policy (implemented in full in Deliverable 2;
/// encoded in [`TransitionPlan`] now so the contract and triple-buffer layout are stable).
#[derive(Debug, Clone, Copy, PartialEq, Default, Serialize, Deserialize)]
#[serde(tag = "mode", rename_all = "snake_case")]
pub enum LowBandPolicy {
    /// Single full-band scalar crossfade (no crossover split).
    #[default]
    FullBand,
    /// Beat-aligned bass swap: A's lows fade out over ~1 beat while B's lows are
    /// held back until `swap_frame` (the aligned downbeat).
    BassSwap {
        crossover_hz: f32,
        swap_frame: u64,
        swap_len_frames: u64,
        mono_below_crossover: bool,
        lfe_policy: LfePolicy,
    },
    /// Simple mode: delay B's lows by 25–50% of transition length and shorten A's low fade.
    SimpleDelay {
        crossover_hz: f32,
        delay_in_frames: u64,
        fade_out_len_frames: u64,
        mono_below_crossover: bool,
        lfe_policy: LfePolicy,
    },
}

/// Optional bounded tempo ramp parameters (off by default; evaluated off-RT or
/// via worker-thread time-stretch within +/-6%).
#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub struct TempoRampPlan {
    pub start_ratio: f32,
    pub end_ratio: f32,
    pub max_deviation_ratio: f32,
}

/// Provenance of a [`TransitionPlan`].
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum PlannedBy {
    /// Computed from Python [`TransitionHints`].
    Hints,
    /// Fallback energy/duration default plan (missing or low-confidence hints).
    #[default]
    Default,
}

impl PlannedBy {
    #[inline]
    pub const fn to_u8(self) -> u8 {
        match self {
            Self::Default => 0,
            Self::Hints => 1,
        }
    }

    #[inline]
    pub const fn from_u8(raw: u8) -> Self {
        match raw {
            1 => Self::Hints,
            _ => Self::Default,
        }
    }
}

/// Loudness analysis summary (EBU R128 / ITU-R BS.1770-4).
#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub struct LoudnessHints {
    pub integrated_lufs: f64,
    pub true_peak_dbtp: f64,
}

/// Leading and trailing silence trim durations in seconds.
#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub struct TrimHints {
    pub lead_in_s: f64,
    pub lead_out_s: f64,
    /// Threshold in dBFS used to compute `lead_in_s` and `lead_out_s` (defaults to -60 dBFS).
    #[serde(default = "default_silence_trim_dbfs_f64")]
    pub threshold_dbfs: f64,
}

fn default_silence_trim_dbfs_f64() -> f64 {
    f64::from(DEFAULT_SILENCE_TRIM_DBFS)
}

/// Single octave/metrical tempo candidate returned by the local tempo estimator.
#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub struct TempoCandidate {
    pub bpm: f64,
    pub confidence: f64,
}

/// Local tempo estimate for a track's head (~first 30 s) or tail (~last 30 s).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct TempoSection {
    pub bpm: f64,
    pub confidence: f64,
    pub candidates: Vec<TempoCandidate>,
}

/// Local tempo estimates at head and tail (not a single global BPM).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct TempoHints {
    pub head: TempoSection,
    pub tail: TempoSection,
}

/// Beat-grid and downbeat locations near track boundaries.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct BeatHints {
    pub beats_per_bar: u8,
    pub head_downbeats_s: Vec<f64>,
    pub tail_downbeats_s: Vec<f64>,
}

/// Short-time RMS energy envelopes near head and tail.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct EnergyHints {
    pub hop_s: f64,
    pub head_rms_db: Vec<f64>,
    pub tail_rms_db: Vec<f64>,
}

/// Low-frequency energy profile for bass-policy selection.
#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub struct BassHints {
    pub low_band_energy_ratio: f64,
    pub kick_dominant: bool,
}

/// Musical character of the track intro.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum IntroKind {
    Instrumental,
    Vocal,
    Sparse,
    Full,
    Silence,
}

/// Detected intro boundary and character.
#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub struct IntroHints {
    pub end_s: f64,
    pub kind: IntroKind,
}

/// Musical ending style of the track outro.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum OutroKind {
    Fade,
    Hard,
    Ring,
}

/// Detected outro start and ending style.
#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub struct OutroHints {
    pub start_s: f64,
    pub kind: OutroKind,
}

/// Analysis provenance metadata.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct AnalysisMeta {
    pub version: String,
    pub method: String,
    pub overall_confidence: f64,
}

/// Versioned JSON contract produced asynchronously by Python offline analysis
/// and consumed by the Rust transition planner (never on the audio thread).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct TransitionHints {
    pub schema_version: u32,
    pub content_id: String,
    pub sample_rate: u32,
    pub duration_s: f64,
    pub loudness: LoudnessHints,
    pub trim: TrimHints,
    pub tempo: TempoHints,
    pub beats: BeatHints,
    pub energy: EnergyHints,
    pub bass: BassHints,
    pub intro: IntroHints,
    pub outro: OutroHints,
    pub analysis: AnalysisMeta,
    /// Optional album/mix continuity identifier; consecutive tracks sharing a group skip crossfading.
    #[serde(default)]
    pub gapless_group_id: Option<String>,
    /// True if track metadata marks this track as part of a gapless/continuous mix.
    #[serde(default)]
    pub is_continuous_mix: bool,
}

impl TransitionHints {
    /// Parses and validates a versioned JSON payload from the Python analyzer.
    pub fn from_json_str(raw: &str) -> Result<Self, ContractError> {
        let hints: Self =
            serde_json::from_str(raw).map_err(|err| ContractError::Json(err.to_string()))?;
        hints.validate()?;
        Ok(hints)
    }

    /// Validates invariants required by the planner before any planning math runs.
    pub fn validate(&self) -> Result<(), ContractError> {
        if self.schema_version != TRANSITION_HINTS_SCHEMA_VERSION {
            return Err(ContractError::UnsupportedSchemaVersion {
                found: self.schema_version,
                expected: TRANSITION_HINTS_SCHEMA_VERSION,
            });
        }
        if self.content_id.trim().is_empty() {
            return Err(ContractError::InvalidField {
                field: "content_id",
                reason: "must be non-empty",
            });
        }
        if !(8_000..=384_000).contains(&self.sample_rate) {
            return Err(ContractError::InvalidField {
                field: "sample_rate",
                reason: "must be within 8000..=384000 Hz",
            });
        }
        if !self.duration_s.is_finite() || self.duration_s <= 0.0 {
            return Err(ContractError::InvalidField {
                field: "duration_s",
                reason: "must be finite and > 0",
            });
        }
        if !self.loudness.integrated_lufs.is_finite() || !self.loudness.true_peak_dbtp.is_finite() {
            return Err(ContractError::InvalidField {
                field: "loudness",
                reason: "integrated_lufs and true_peak_dbtp must be finite",
            });
        }
        if !self.trim.lead_in_s.is_finite()
            || !self.trim.lead_out_s.is_finite()
            || self.trim.lead_in_s < 0.0
            || self.trim.lead_out_s < 0.0
            || (self.trim.lead_in_s + self.trim.lead_out_s) > self.duration_s
        {
            return Err(ContractError::InvalidField {
                field: "trim",
                reason: "lead_in_s and lead_out_s must be >= 0 and sum <= duration_s",
            });
        }
        if !(1..=16).contains(&self.beats.beats_per_bar) {
            return Err(ContractError::InvalidField {
                field: "beats.beats_per_bar",
                reason: "must be within 1..=16",
            });
        }
        if !self.energy.hop_s.is_finite() || self.energy.hop_s <= 0.0 {
            return Err(ContractError::InvalidField {
                field: "energy.hop_s",
                reason: "must be finite and > 0",
            });
        }
        if !self.bass.low_band_energy_ratio.is_finite()
            || !(0.0..=1.0).contains(&self.bass.low_band_energy_ratio)
        {
            return Err(ContractError::InvalidField {
                field: "bass.low_band_energy_ratio",
                reason: "must be within 0.0..=1.0",
            });
        }
        if !self.analysis.overall_confidence.is_finite()
            || !(0.0..=1.0).contains(&self.analysis.overall_confidence)
        {
            return Err(ContractError::InvalidField {
                field: "analysis.overall_confidence",
                reason: "must be within 0.0..=1.0",
            });
        }
        Ok(())
    }
}

/// Internal real-time-safe transition plan passed from the Rust planner thread
/// to the audio callback through the wait-free [`crate::PlanTripleBuffer`].
///
/// Strictly `Copy` with no heap indirection so handing it to the audio thread
/// performs zero allocations and zero locks.
#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub struct TransitionPlan {
    /// Monotonic plan identifier for telemetry and state reconciliation.
    pub plan_id: u64,
    /// Outgoing track frame index at which crossfade progress `p = 0` begins.
    pub start_frame_out: u64,
    /// Incoming track frame offset at which Deck B begins reading at `p = 0`.
    pub start_frame_in: u64,
    /// Total crossfade duration in frames (`0` when `skip_crossfade == true`).
    pub len_frames: u64,
    /// Fade curve law (`EqualPower`, `EqualGain`, or `Compromise45Db`).
    pub curve: CurveLaw,
    /// Low-band management policy.
    pub low_policy: LowBandPolicy,
    /// Optional bounded tempo ramp (off by default).
    pub tempo_ramp: Option<TempoRampPlan>,
    /// Pre-mix loudness normalization gain for outgoing track A in dB.
    pub gain_out_db: f32,
    /// Pre-mix loudness normalization gain for incoming track B in dB.
    pub gain_in_db: f32,
    /// Whether this plan was produced from Python hints or fallback defaults.
    pub planned_by: PlannedBy,
    /// True when crossfading must be skipped (gapless/continuous album or track too short).
    pub skip_crossfade: bool,
}

impl Default for TransitionPlan {
    fn default() -> Self {
        Self {
            plan_id: 0,
            start_frame_out: 0,
            start_frame_in: 0,
            len_frames: 0,
            curve: CurveLaw::EqualPower,
            low_policy: LowBandPolicy::FullBand,
            tempo_ramp: None,
            gain_out_db: 0.0,
            gain_in_db: 0.0,
            planned_by: PlannedBy::Default,
            skip_crossfade: true,
        }
    }
}

impl TransitionPlan {
    /// Builds a fallback default equal-power plan when hints are unavailable,
    /// shrinking the overlap cleanly if either track is too short for the requested
    /// user duration.
    pub fn default_fallback(
        plan_id: u64,
        sample_rate_hz: u32,
        out_total_frames: u64,
        in_total_frames: u64,
        out_trim_tail_frames: u64,
        in_trim_head_frames: u64,
        settings: CrossfadeSettings,
        gain_out_db: f32,
        gain_in_db: f32,
    ) -> Self {
        if !settings.enabled || sample_rate_hz == 0 {
            return Self {
                plan_id,
                start_frame_out: out_total_frames.saturating_sub(out_trim_tail_frames),
                start_frame_in: in_trim_head_frames.min(in_total_frames),
                len_frames: 0,
                curve: settings.curve_override.unwrap_or(CurveLaw::EqualPower),
                low_policy: LowBandPolicy::FullBand,
                tempo_ramp: None,
                gain_out_db: sanitize_gain_db(gain_out_db),
                gain_in_db: sanitize_gain_db(gain_in_db),
                planned_by: PlannedBy::Default,
                skip_crossfade: true,
            };
        }

        let effective_out = out_total_frames.saturating_sub(out_trim_tail_frames);
        let effective_in = in_total_frames.saturating_sub(in_trim_head_frames);
        let requested_s = settings.clamped_duration_s();
        let requested_frames = (requested_s * f64::from(sample_rate_hz)).round() as u64;

        // Shrink to at most 40% of the shorter track so short tracks are never consumed.
        let max_safe_frames = (effective_out.min(effective_in).saturating_mul(2)) / 5;
        let len_frames = requested_frames.min(max_safe_frames);

        // Skip crossfade if usable overlap is below 250 ms.
        let min_viable_frames = u64::from(sample_rate_hz) / 4;
        if len_frames < min_viable_frames {
            return Self {
                plan_id,
                start_frame_out: effective_out,
                start_frame_in: in_trim_head_frames.min(in_total_frames),
                len_frames: 0,
                curve: settings.curve_override.unwrap_or(CurveLaw::EqualPower),
                low_policy: LowBandPolicy::FullBand,
                tempo_ramp: None,
                gain_out_db: sanitize_gain_db(gain_out_db),
                gain_in_db: sanitize_gain_db(gain_in_db),
                planned_by: PlannedBy::Default,
                skip_crossfade: true,
            };
        }

        Self {
            plan_id,
            start_frame_out: effective_out.saturating_sub(len_frames),
            start_frame_in: in_trim_head_frames.min(in_total_frames),
            len_frames,
            curve: settings.curve_override.unwrap_or(CurveLaw::EqualPower),
            low_policy: LowBandPolicy::FullBand,
            tempo_ramp: None,
            gain_out_db: sanitize_gain_db(gain_out_db),
            gain_in_db: sanitize_gain_db(gain_in_db),
            planned_by: PlannedBy::Default,
            skip_crossfade: false,
        }
    }
}

/// User-facing crossfade configuration crossing the Kotlin/UniFFI boundary.
#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub struct CrossfadeSettings {
    pub enabled: bool,
    /// User-selected crossfade length in seconds (clamped to `3.0..=12.0`).
    pub duration_s: f64,
    /// Optional explicit curve law override; `None` lets the planner select automatically.
    pub curve_override: Option<CurveLaw>,
    /// Target integrated loudness in LUFS (default `-14.0`).
    pub target_lufs: f64,
    /// Silence trim threshold in dBFS (default `-60.0`).
    pub silence_trim_threshold_dbfs: f32,
    /// Fast fade duration on user skip during active fade (`300..=800 ms`).
    pub fast_skip_fade_ms: u16,
}

impl Default for CrossfadeSettings {
    fn default() -> Self {
        Self {
            enabled: true,
            duration_s: 6.0,
            curve_override: None,
            target_lufs: DEFAULT_TARGET_LUFS,
            silence_trim_threshold_dbfs: DEFAULT_SILENCE_TRIM_DBFS,
            fast_skip_fade_ms: DEFAULT_FAST_SKIP_MS,
        }
    }
}

impl CrossfadeSettings {
    #[inline]
    pub fn clamped_duration_s(&self) -> f64 {
        if self.duration_s.is_finite() {
            self.duration_s.clamp(MIN_CROSSFADE_S, MAX_CROSSFADE_S)
        } else {
            6.0
        }
    }

    #[inline]
    pub fn clamped_fast_skip_ms(&self) -> u16 {
        self.fast_skip_fade_ms
            .clamp(MIN_FAST_SKIP_MS, MAX_FAST_SKIP_MS)
    }
}

/// Result of leading/trailing silence detection across planar channels.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SilenceTrimResult {
    pub lead_in_frames: usize,
    pub lead_out_frames: usize,
    pub total_frames: usize,
}

/// Computes leading and trailing silence frame counts across all provided planar
/// channels using `threshold_dbfs` (default `-60.0 dBFS`).
///
/// A frame is considered non-silent if **any** channel has `|sample| >= 10^(threshold_dbfs / 20)`.
pub fn detect_silence_trim_frames(planes: &[&[f32]], threshold_dbfs: f32) -> SilenceTrimResult {
    let Some(first_plane) = planes.first() else {
        return SilenceTrimResult {
            lead_in_frames: 0,
            lead_out_frames: 0,
            total_frames: 0,
        };
    };

    let total_frames = planes.iter().map(|p| p.len()).min().unwrap_or(0);
    if total_frames == 0 || first_plane.is_empty() {
        return SilenceTrimResult {
            lead_in_frames: 0,
            lead_out_frames: 0,
            total_frames: 0,
        };
    }

    let safe_db = if threshold_dbfs.is_finite() {
        threshold_dbfs.clamp(-120.0, -6.0)
    } else {
        DEFAULT_SILENCE_TRIM_DBFS
    };
    let threshold_lin = 10.0_f64.powf(f64::from(safe_db) / 20.0) as f32;

    let mut earliest_non_silent = total_frames;
    let mut earliest_trailing_non_silent_rev = total_frames;

    for plane in planes {
        let active = plane.iter().take(total_frames);
        if let Some(pos) = active
            .clone()
            .position(|&s| s.is_finite() && s.abs() >= threshold_lin)
        {
            if pos < earliest_non_silent {
                earliest_non_silent = pos;
            }
        }
        if let Some(rev_pos) = active
            .rev()
            .position(|&s| s.is_finite() && s.abs() >= threshold_lin)
        {
            if rev_pos < earliest_trailing_non_silent_rev {
                earliest_trailing_non_silent_rev = rev_pos;
            }
        }
    }

    if earliest_non_silent >= total_frames {
        return SilenceTrimResult {
            lead_in_frames: total_frames,
            lead_out_frames: 0,
            total_frames,
        };
    }

    let lead_out_frames = earliest_trailing_non_silent_rev
        .min(total_frames.saturating_sub(earliest_non_silent));

    SilenceTrimResult {
        lead_in_frames: earliest_non_silent,
        lead_out_frames,
        total_frames,
    }
}

/// Computes pre-mix loudness matching gain in dB from track integrated LUFS
/// and true-peak measurement, preventing true-peak overshoot above `true_peak_ceiling_dbtp`
/// (default `-1.0 dBTP`) and clamping to `[MIN_LOUDNESS_GAIN_DB, MAX_LOUDNESS_GAIN_DB]`.
pub fn compute_loudness_gain_db(
    integrated_lufs: f64,
    true_peak_dbtp: f64,
    target_lufs: f64,
    true_peak_ceiling_dbtp: f64,
) -> f32 {
    if !integrated_lufs.is_finite() || !target_lufs.is_finite() {
        return 0.0;
    }
    let raw_gain = target_lufs - integrated_lufs;
    let ceiling = if true_peak_ceiling_dbtp.is_finite() {
        true_peak_ceiling_dbtp
    } else {
        DEFAULT_TRUE_PEAK_CEILING_DBTP
    };
    let peak_capped = if true_peak_dbtp.is_finite() {
        raw_gain.min(ceiling - true_peak_dbtp)
    } else {
        raw_gain
    };
    sanitize_gain_db(peak_capped as f32)
}

#[inline]
fn sanitize_gain_db(gain_db: f32) -> f32 {
    if gain_db.is_finite() {
        gain_db.clamp(MIN_LOUDNESS_GAIN_DB, MAX_LOUDNESS_GAIN_DB)
    } else {
        0.0
    }
}
