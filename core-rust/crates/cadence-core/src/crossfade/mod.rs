pub mod contracts;
pub mod gains;
pub mod handoff;
pub mod limiter;
pub mod mixer;
pub mod state;

pub use contracts::{
    parse_transition_hints_json, AnalysisMeta, BassHints, BeatHints, CrossfadeSettings, CurveLaw,
    EnergyHints, IntroHint, IntroKind, LoudnessHints, LowBandPolicy, OutroHint, OutroKind,
    PlannedBy, TempoCandidate, TempoHints, TempoRampPlan, TempoSection, TransitionHints,
    TransitionPlan, TrimHints, DEFAULT_CROSSFADE_DURATION_MS, DEFAULT_CROSSOVER_HZ,
    DEFAULT_SILENCE_THRESHOLD_DBFS, DEFAULT_TARGET_LUFS, MAX_CROSSFADE_DURATION_MS,
    MIN_CROSSFADE_DURATION_MS, TRANSITION_HINTS_SCHEMA_VERSION,
};
pub use gains::{
    compute_loudness_gain_db, db_to_linear, exact_curve_gains_f64, trim_silence_bounds, GainLut,
    GainSmoother, PerBlockGainRamp, RotatingPhasor,
};
pub use handoff::{
    new_plan_triple_buffer, PlanTripleReader, PlanTripleWriter, PlanarSpscRingBuffer, RtCommand,
    SpscCommandQueue, MAX_PLANAR_CHANNELS,
};
pub use limiter::{ChannelLinkedSoftLimiter, LookaheadLimiter};
pub use mixer::{
    sanitize_and_flush_denormal, CrossfadeMixer, PreallocatedPlanarScratch, MAX_BLOCK_FRAMES,
};
pub use state::{FadeSubState, TransitionState, TransitionStateMachine};
