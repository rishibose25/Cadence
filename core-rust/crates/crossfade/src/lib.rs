//! `cadence_crossfade` — Real-time safe, spatial-audio-safe studio crossfade engine
//! and versioned transition data contracts for Cadence.
//!
//! # Real-Time Safety Guarantees
//! - `#![forbid(unsafe_code)]` across the entire crate.
//! - Clippy denies `unwrap_used`, `expect_used`, `panic`, `indexing_slicing`,
//!   `unreachable`, and `todo` in production code.
//! - Zero heap allocations, zero locks, zero I/O, and zero logging in all audio
//!   callback entry points (`PlanConsumer::poll_*`, `CrossfadeMixer::process_planar`,
//!   `MixLimiter::process_planar`).

#![forbid(unsafe_code)]
#![deny(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::panic,
    clippy::indexing_slicing,
    clippy::unreachable,
    clippy::todo
)]

pub mod contracts;
pub mod crossover;
pub mod gain;
pub mod handoff;
pub mod limiter;
pub mod mixer;
pub mod planner;
pub mod spatial;
pub mod tempo_ramp;

/// Maximum supported planar audio channels (covers mono, stereo, 5.1, 7.1.4, up to 16-ch beds).
pub const MAX_CHANNELS: usize = 16;

/// Minimum user-configurable crossfade duration in seconds.
pub const MIN_CROSSFADE_S: f64 = 3.0;

/// Maximum user-configurable crossfade duration in seconds.
pub const MAX_CROSSFADE_S: f64 = 12.0;

/// Default silence trim threshold in dBFS.
pub const DEFAULT_SILENCE_TRIM_DBFS: f32 = -60.0;

/// Default integrated loudness normalization target in LUFS.
pub const DEFAULT_TARGET_LUFS: f64 = -14.0;

/// Default true-peak ceiling in dBTP applied when computing pre-mix loudness gain.
pub const DEFAULT_TRUE_PEAK_CEILING_DBTP: f64 = -1.0;

/// Minimum fast-skip crossfade duration in milliseconds.
pub const MIN_FAST_SKIP_MS: u16 = 300;

/// Maximum fast-skip crossfade duration in milliseconds.
pub const MAX_FAST_SKIP_MS: u16 = 800;

/// Default fast-skip crossfade duration in milliseconds.
pub const DEFAULT_FAST_SKIP_MS: u16 = 400;

pub use contracts::{
    compute_loudness_gain_db, detect_silence_trim_frames, AnalysisMeta, BassHints, BeatHints,
    ContractError, CrossfadeSettings, CurveLaw, EnergyHints, IntroHints, IntroKind, LfePolicy,
    LoudnessHints, LowBandPolicy, OutroHints, OutroKind, PlannedBy, SilenceTrimResult,
    TempoCandidate, TempoHints, TempoRampPlan, TempoSection, TransitionHints, TransitionPlan,
    TrimHints, TRANSITION_HINTS_SCHEMA_VERSION,
};
pub use crossover::{
    butterworth_q, clamp_crossover_hz, eval_lfe_gains, eval_low_band_gains, eval_mono_blend,
    select_low_band_policy, BiquadCoeffsF64, LowBandConfig, LowBandGainPair, LowBandMode,
    Lr4Channel, MultiChannelLr4, DEFAULT_CROSSOVER_HZ, DENORMAL_THRESHOLD_F64, MAX_CROSSOVER_HZ,
    MIN_CROSSOVER_HZ,
};
pub use gain::{
    db_to_linear_f32, db_to_linear_f64, eval_curve_exact_f64, flush_denormal, sanitize_sample,
    BlockRampGainEvaluator, GainPair, LutGainEvaluator, PhasorGainEvaluator, SmoothedGain,
    DENORMAL_THRESHOLD, LUT_INTERVALS,
};
pub use handoff::{
    ControlCommand, PlanConsumer, PlanPublisher, PlanTripleBuffer, RtTelemetrySnapshot,
    TransitionState,
};
pub use limiter::{LimiterConfig, LimiterMode, MixLimiter, MAX_LOOKAHEAD_FRAMES};
pub use mixer::{
    CrossfadeError, CrossfadeMixer, IncomingDemand, IncomingSlice, MixBlockResult, MixerConfig,
    PlanarView, PlanarViewMut,
};
pub use planner::{
    plan_transition, PlanDiagnostics, PlanOutcome, PlanRequest, PlannerConfig, PlannerCostWeights,
    SkipReason, TrackFrameInfo, DEFAULT_MAX_TEMPO_DELTA_RATIO, DEFAULT_MIN_TEMPO_CONFIDENCE,
    DEFAULT_MIN_TRACK_FOR_CROSSFADE_S, MAX_DURATION_ADAPT_RATIO,
};
pub use spatial::{
    apply_mid_side_gain_in_place, build_layout_matrix, eval_stereo_width_side_gains,
    measure_stereo_width, select_common_layout, ChannelLayout, LfeDownmixPolicy, MixMatrix,
    NoOpSpatialRenderer, SpatialCrossfadePipeline, SpatialOutputMode, SpatialRenderer,
    StereoWidthConfig, StereoWidthEstimate,
};
pub use tempo_ramp::{
    clamp_tempo_ramp, estimate_input_frames_for_ramp, WsolaConfig, WsolaTimeStretcher,
    MAX_TEMPO_RAMP_DEVIATION,
};
