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

use serde::{Deserialize, Serialize};

use crate::error::CoreError;

/// Current supported schema version for Python -> Rust `TransitionHints` JSON payloads.
pub const TRANSITION_HINTS_SCHEMA_VERSION: u32 = 1;

pub const MIN_CROSSFADE_DURATION_MS: u32 = 3_000;
pub const MAX_CROSSFADE_DURATION_MS: u32 = 12_000;
pub const DEFAULT_CROSSFADE_DURATION_MS: u32 = 6_000;
pub const DEFAULT_TARGET_LUFS: f32 = -14.0;
pub const DEFAULT_SILENCE_THRESHOLD_DBFS: f32 = -60.0;
pub const DEFAULT_CROSSOVER_HZ: f32 = 150.0;

/// Gain law for crossfade mixing over normalized progress `p in [0, 1]`.
///
/// Note: A "logarithmic" (dB-linear) fade is a completely different single-channel fader law
/// (`g(p) = 10^((1-p)*L_min/20)`) and does NOT preserve power in a two-track crossfade;
/// it is intentionally excluded from `CurveLaw`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, uniffi::Enum)]
#[serde(rename_all = "snake_case")]
pub enum CurveLaw {
    /// Constant-power law for uncorrelated material:
    /// `g_out(p) = cos(p * pi / 2)`, `g_in(p) = sin(p * pi / 2)` (`g_out^2 + g_in^2 = 1`).
    EqualPower,
    /// Linear amplitude law for identical / highly correlated material (e.g., repeat-one or
    /// phase-locked continuous mixes), avoiding the +3.01 dB center boost:
    /// `g_out(p) = 1 - p`, `g_in(p) = p` (`g_out + g_in = 1`).
    EqualGain,
    /// Compromise law (~ -4.515 dB center per track) for unknown correlation:
    /// `g_out(p) = cos^1.5(p * pi / 2)`, `g_in(p) = sin^1.5(p * pi / 2)`.
    /// Bounds worst-case center excursion to +/-1.505 dB for both uncorrelated and correlated sums.
    Compromise45Db,
}

impl Default for CurveLaw {
    fn default() -> Self {
        Self::EqualPower
    }
}

/// Low-band crossover / bass management policy (implemented in DSP in Deliverable 2).
#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
#[serde(tag = "mode", rename_all = "snake_case")]
pub enum LowBandPolicy {
    /// Full-band equal-power crossfade without low-band split.
    FullBand,
    /// Linkwitz-Riley 4th-order split: outgoing lows fade over ~1 beat while incoming lows
    /// are held back until the aligned downbeat (`swap_progress` in `[0, 1]`).
    BassSwap {
        crossover_hz: f32,
        swap_progress: f32,
        out_fade_span: f32,
        mono_low_overlap: bool,
    },
    /// Simple mode when tempo confidence is insufficient: delay B's lows by 25..50% of
    /// transition length and shorten A's low fade.
    SimpleDelay {
        crossover_hz: f32,
        in_delay_fraction: f32,
        out_fade_fraction: f32,
        mono_low_overlap: bool,
    },
}

impl Default for LowBandPolicy {
    fn default() -> Self {
        Self::FullBand
    }
}

/// Optional bounded tempo-ramp parameters (off by default, Deliverable 4).
#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub struct TempoRampPlan {
    /// Initial playback-rate multiplier for incoming track (bounded within [0.94, 1.06]).
    pub start_rate_ratio: f32,
    /// Target playback-rate multiplier at end of ramp (normally 1.0).
    pub end_rate_ratio: f32,
    /// Number of frames over which the tempo ramp relaxes to `end_rate_ratio`.
    pub ramp_frames: u64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum PlannedBy {
    Hints,
    Default,
}

/// Internal real-time-safe transition plan handed to the audio thread via wait-free TripleBuffer.
/// Strictly `Copy` with zero heap allocations.
#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub struct TransitionPlan {
    /// Monotonic plan identifier (`0` indicates no valid plan).
    pub plan_id: u64,
    /// Frame index in outgoing track (Track A, after lead-in trim) where fade begins.
    pub start_frame_out: u64,
    /// Frame offset in incoming track (Track B, after lead-in trim) where fade begins.
    pub start_frame_in: u64,
    /// Total overlap length in output frames (`>= 1` when `valid == true`).
    pub len_frames: u64,
    /// Fade gain law.
    pub curve: CurveLaw,
    /// Low-frequency crossover & bass swap policy.
    pub low_policy: LowBandPolicy,
    /// Optional bounded tempo ramp (off by default).
    pub tempo_ramp: Option<TempoRampPlan>,
    /// Pre-mix loudness normalization gain for outgoing track (dB).
    pub gain_out_db: f32,
    /// Pre-mix loudness normalization gain for incoming track (dB).
    pub gain_in_db: f32,
    /// Additional pre-limiter headroom trim (dB, <= 0.0) applied during overlap.
    pub headroom_db: f32,
    /// Provenance of plan (`Hints` vs `Default` fallback).
    pub planned_by: PlannedBy,
    /// Whether this plan is armed/valid for execution.
    pub valid: bool,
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
            headroom_db: 0.0,
            planned_by: PlannedBy::Default,
            valid: false,
        }
    }
}

/// User-facing crossfade settings crossing the Kotlin/UniFFI boundary.
#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct CrossfadeSettings {
    pub enabled: bool,
    /// Requested crossfade duration in milliseconds, clamped to `[3000, 12000]`.
    pub duration_ms: u32,
    pub curve_law: CurveLaw,
    pub beat_align_enabled: bool,
    pub low_band_management_enabled: bool,
    pub crossover_hz: f32,
    pub mono_low_overlap: bool,
    pub tempo_ramp_enabled: bool,
    pub target_lufs: f32,
    pub silence_threshold_dbfs: f32,
}

impl Default for CrossfadeSettings {
    fn default() -> Self {
        Self {
            enabled: true,
            duration_ms: DEFAULT_CROSSFADE_DURATION_MS,
            curve_law: CurveLaw::EqualPower,
            beat_align_enabled: true,
            low_band_management_enabled: true,
            crossover_hz: DEFAULT_CROSSOVER_HZ,
            mono_low_overlap: false,
            tempo_ramp_enabled: false,
            target_lufs: DEFAULT_TARGET_LUFS,
            silence_threshold_dbfs: DEFAULT_SILENCE_THRESHOLD_DBFS,
        }
    }
}

impl CrossfadeSettings {
    pub fn sanitized(self) -> Self {
        Self {
            enabled: self.enabled,
            duration_ms: self
                .duration_ms
                .clamp(MIN_CROSSFADE_DURATION_MS, MAX_CROSSFADE_DURATION_MS),
            curve_law: self.curve_law,
            beat_align_enabled: self.beat_align_enabled,
            low_band_management_enabled: self.low_band_management_enabled,
            crossover_hz: if self.crossover_hz.is_finite() {
                self.crossover_hz.clamp(100.0, 200.0)
            } else {
                DEFAULT_CROSSOVER_HZ
            },
            mono_low_overlap: self.mono_low_overlap,
            tempo_ramp_enabled: self.tempo_ramp_enabled,
            target_lufs: if self.target_lufs.is_finite() {
                self.target_lufs.clamp(-24.0, -8.0)
            } else {
                DEFAULT_TARGET_LUFS
            },
            silence_threshold_dbfs: if self.silence_threshold_dbfs.is_finite() {
                self.silence_threshold_dbfs.clamp(-90.0, -30.0)
            } else {
                DEFAULT_SILENCE_THRESHOLD_DBFS
            },
        }
    }
}

// ============================================================================
// Python -> Rust TransitionHints Data Contract (versioned JSON)
// ============================================================================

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
    pub intro: IntroHint,
    pub outro: OutroHint,
    pub analysis: AnalysisMeta,
    /// Optional metadata flag for gapless/continuous album suites (skips crossfade).
    #[serde(default)]
    pub is_continuous_track: bool,
    /// Optional album/gapless group ID; consecutive matching IDs skip crossfading.
    #[serde(default)]
    pub gapless_group_id: Option<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub struct LoudnessHints {
    pub integrated_lufs: f32,
    pub true_peak_dbtp: f32,
}

#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub struct TrimHints {
    pub lead_in_s: f64,
    pub lead_out_s: f64,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct TempoHints {
    pub head: TempoSection,
    pub tail: TempoSection,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct TempoSection {
    pub bpm: Option<f32>,
    pub confidence: f32,
    pub candidates: Vec<TempoCandidate>,
}

#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub struct TempoCandidate {
    pub bpm: f32,
    pub weight: f32,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct BeatHints {
    pub beats_per_bar: u8,
    pub head_downbeats_s: Vec<f64>,
    pub tail_downbeats_s: Vec<f64>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct EnergyHints {
    pub hop_s: f64,
    pub head_rms_db: Vec<f32>,
    pub tail_rms_db: Vec<f32>,
}

#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub struct BassHints {
    pub low_band_energy_ratio: f32,
    pub kick_dominant: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum IntroKind {
    Fade,
    Hard,
    Beat,
    Ambient,
    Unknown,
}

#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub struct IntroHint {
    pub end_s: f64,
    pub kind: IntroKind,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum OutroKind {
    Fade,
    Hard,
    Ring,
}

#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub struct OutroHint {
    pub start_s: f64,
    pub kind: OutroKind,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct AnalysisMeta {
    pub version: String,
    pub method: String,
    pub overall_confidence: f32,
}

/// Parses and validates a versioned `TransitionHints` JSON payload from the Python analyzer.
pub fn parse_transition_hints_json(raw_json: &str) -> Result<TransitionHints, CoreError> {
    let hints: TransitionHints =
        serde_json::from_str(raw_json).map_err(|err| CoreError::Serialization {
            detail: format!("Invalid TransitionHints JSON: {err}"),
        })?;

    if hints.schema_version != TRANSITION_HINTS_SCHEMA_VERSION {
        return Err(CoreError::InvalidDspConfig {
            detail: format!(
                "Unsupported TransitionHints schema_version {} (expected {})",
                hints.schema_version, TRANSITION_HINTS_SCHEMA_VERSION
            ),
        });
    }
    if hints.content_id.trim().is_empty() {
        return Err(CoreError::InvalidDspConfig {
            detail: "TransitionHints.content_id must not be empty".to_string(),
        });
    }
    if hints.sample_rate < 8_000 || !hints.duration_s.is_finite() || hints.duration_s <= 0.0 {
        return Err(CoreError::InvalidDspConfig {
            detail: "TransitionHints has invalid sample_rate or duration_s".to_string(),
        });
    }
    if !hints.loudness.integrated_lufs.is_finite() || !hints.loudness.true_peak_dbtp.is_finite() {
        return Err(CoreError::InvalidDspConfig {
            detail: "TransitionHints loudness fields must be finite".to_string(),
        });
    }
    if !hints.trim.lead_in_s.is_finite()
        || !hints.trim.lead_out_s.is_finite()
        || hints.trim.lead_in_s < 0.0
        || hints.trim.lead_out_s < 0.0
    {
        return Err(CoreError::InvalidDspConfig {
            detail: "TransitionHints trim offsets must be finite and non-negative".to_string(),
        });
    }

    Ok(hints)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_hints_json(schema_version: u32) -> String {
        format!(
            r#"{{
  "schema_version": {schema_version},
  "content_id": "track-abc",
  "sample_rate": 48000,
  "duration_s": 214.5,
  "loudness": {{ "integrated_lufs": -11.8, "true_peak_dbtp": -0.6 }},
  "trim": {{ "lead_in_s": 0.12, "lead_out_s": 0.85 }},
  "tempo": {{
    "head": {{ "bpm": 122.0, "confidence": 0.91, "candidates": [{{ "bpm": 122.0, "weight": 0.91 }}, {{ "bpm": 61.0, "weight": 0.09 }}] }},
    "tail": {{ "bpm": 122.1, "confidence": 0.88, "candidates": [{{ "bpm": 122.1, "weight": 0.88 }}] }}
  }},
  "beats": {{ "beats_per_bar": 4, "head_downbeats_s": [0.25, 2.21], "tail_downbeats_s": [208.1, 210.07] }},
  "energy": {{ "hop_s": 0.5, "head_rms_db": [-28.0, -20.5], "tail_rms_db": [-16.2, -24.8] }},
  "bass": {{ "low_band_energy_ratio": 0.42, "kick_dominant": true }},
  "intro": {{ "end_s": 14.0, "kind": "beat" }},
  "outro": {{ "start_s": 198.0, "kind": "fade" }},
  "analysis": {{ "version": "1.0.0", "method": "librosa_plp_r128", "overall_confidence": 0.89 }}
}}"#
        )
    }

    #[test]
    fn parses_valid_transition_hints_json() {
        let parsed = parse_transition_hints_json(&sample_hints_json(1)).expect("valid hints");
        assert_eq!(parsed.content_id, "track-abc");
        assert_eq!(parsed.beats.beats_per_bar, 4);
        assert_eq!(parsed.outro.kind, OutroKind::Fade);
        assert!(!parsed.is_continuous_track);
    }

    #[test]
    fn rejects_incompatible_schema_version() {
        let err = parse_transition_hints_json(&sample_hints_json(99)).expect_err("must fail");
        assert!(matches!(err, CoreError::InvalidDspConfig { .. }));
    }

    #[test]
    fn settings_sanitize_clamps_3s_to_12s() {
        let low = CrossfadeSettings {
            duration_ms: 500,
            crossover_hz: 40.0,
            ..Default::default()
        }
        .sanitized();
        assert_eq!(low.duration_ms, 3_000);
        assert!((low.crossover_hz - 100.0).abs() < 1e-6);

        let high = CrossfadeSettings {
            duration_ms: 30_000,
            crossover_hz: 500.0,
            ..Default::default()
        }
        .sanitized();
        assert_eq!(high.duration_ms, 12_000);
        assert!((high.crossover_hz - 200.0).abs() < 1e-6);
    }
}
