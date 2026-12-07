//! `cadence_dsp` — Unified, lock-free, allocation-free Rust audio DSP engine.
//!
//! Designed to serve both Cadence's Oboe native audio callback and ExoPlayer's
//! Media3 `AudioProcessor` (via thin JNI direct-`ByteBuffer` shim)
//! with identical per-frame math across all audio sources.

#![forbid(unsafe_code)]

pub mod biquad;
pub mod crossfade;
pub mod delay;
pub mod effects;
pub mod limiter;
pub mod params;
pub mod pipeline;
pub mod reverb;
pub mod spatial8d;

pub use biquad::{
    flush_denormal, sanitize_sample, BiquadCoeffs, EqFilterKind, SmoothedBiquad, DEFAULT_BAND_Q,
    DENORMAL_THRESHOLD, EQ_BAND_FREQS_HZ,
};
pub use crossfade::{BypassCrossfader, SmoothedGain};
pub use delay::{
    StereoDelay, DEFAULT_DELAY_FEEDBACK, DEFAULT_DELAY_MIX, DEFAULT_DELAY_TIME_MS,
    MAX_DELAY_FEEDBACK, MAX_DELAY_MIX, MAX_DELAY_TIME_MS, MIN_DELAY_TIME_MS,
};
pub use effects::{
    CrossfeedProcessor, LoudnessEnhancerProcessor, StereoWidthBalance, VoiceClarityProcessor,
    DEFAULT_BALANCE, DEFAULT_CROSSFEED_AMOUNT, DEFAULT_LOUDNESS_ENHANCER_DB, DEFAULT_STEREO_WIDTH,
    DEFAULT_VOICE_CLARITY_AMOUNT, MAX_BALANCE, MAX_LOUDNESS_ENHANCER_DB, MAX_STEREO_WIDTH,
    MIN_BALANCE, MIN_STEREO_WIDTH,
};
pub use limiter::{db_to_linear, PeakLimiter};
pub use params::{
    cascade_magnitude_db, AtomicDspParamBridge, DspParamsSnapshot, EqBandParams,
    DEFAULT_CROSSFADE_MS, EQ_BAND_COUNT, MAX_AUTO_HEADROOM_REDUCTION_DB, MAX_BAND_GAIN_DB,
    MAX_BASS_BOOST_DB, MAX_CROSSFADE_MS, MAX_LIMITER_CEILING_DB, MAX_PREAMP_DB, MIN_BAND_GAIN_DB,
    MIN_CROSSFADE_MS, MIN_LIMITER_CEILING_DB, MIN_PREAMP_DB,
};
pub use pipeline::{
    AudioFormatConfig, DspError, DspPipeline, MAX_SAMPLE_RATE_HZ, MIN_SAMPLE_RATE_HZ,
};
pub use reverb::{
    ReverbMode, StereoReverb, DEFAULT_REVERB_DAMPING, DEFAULT_REVERB_MIX, DEFAULT_REVERB_ROOM_SIZE,
    MAX_REVERB_MIX,
};
pub use spatial8d::{
    Spatial8dDirection, Spatial8dProcessor, DEFAULT_SPATIAL_8D_DEPTH,
    DEFAULT_SPATIAL_8D_PERIOD_SEC, MAX_SPATIAL_8D_PERIOD_SEC, MIN_SPATIAL_8D_PERIOD_SEC,
    SPATIAL_8D_HEADPHONES_NOTE,
};
