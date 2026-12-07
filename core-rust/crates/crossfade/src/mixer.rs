//! Core real-time planar `f32` equal-power crossfade mixing engine with integrated
//! Linkwitz-Riley 4th-order (LR4) low-band crossover and bass policies (R1, R3, R4, R5).
//!
//! # Guarantees
//! - Planar `f32` layout supporting `1..=16` channels and arbitrary block sizes
//!   (including `1..=8192` frames, with mid-block transition start/end).
//! - Applies one identical scalar gain per track across all channels so spatial
//!   inter-channel level and phase cues are preserved exactly (R4).
//! - When `LowBandPolicy::BassSwap` or `LowBandPolicy::SimpleDelay` is active,
//!   splits all non-LFE channels through identical `f64`-designed LR4 crossovers
//!   and routes the optional LFE channel through its dedicated [`LfePolicy`].
//! - Pre-mix loudness normalization (`SmoothedGain`) + post-mix multi-channel
//!   linked limiter (`MixLimiter`) preventing correlated sums from exceeding `0 dBFS`.
//! - Strictly `#![forbid(unsafe_code)]`, zero heap allocations, zero locks,
//!   zero slice indexing, and zero panics in `process_planar`.

use thiserror::Error;

use crate::contracts::{CurveLaw, LfePolicy, LowBandPolicy, TransitionPlan};
use crate::crossover::{
    eval_lfe_gains, eval_low_band_gains, eval_mono_blend, LowBandGainPair, MultiChannelLr4,
    DEFAULT_CROSSOVER_HZ,
};
use crate::gain::{
    db_to_linear_f64, flush_denormal, sanitize_sample, PhasorGainEvaluator, SmoothedGain,
};
use crate::handoff::{ControlCommand, PlanConsumer, TransitionState};
use crate::limiter::{LimiterConfig, MixLimiter};
use crate::{MAX_CHANNELS, MAX_FAST_SKIP_MS, MIN_FAST_SKIP_MS};

const CHUNK_FRAMES: usize = 128;
const MICRO_FADE_MS: f64 = 10.0;
const NORM_SMOOTH_MS: f64 = 15.0;
const UNDERRUN_DEGRADE_MS: f64 = 150.0;

/// Errors returned on invalid audio buffer dimensions or unsupported configuration.
#[derive(Debug, Error, Clone, PartialEq, Eq)]
pub enum CrossfadeError {
    #[error("unsupported channel count {0}; must be in 1..={MAX_CHANNELS}")]
    InvalidChannelCount(usize),
    #[error("unsupported sample rate {0} Hz; must be in 8000..=384000")]
    InvalidSampleRate(u32),
    #[error("planar channel slice lengths do not match expected frame count {expected}")]
    MismatchedPlaneLength { expected: usize },
    #[error("buffer channel count mismatch: outgoing={outgoing}, output={output}")]
    ChannelCountMismatch { outgoing: usize, output: usize },
    #[error("buffer frame count mismatch: outgoing={outgoing}, output={output}")]
    FrameCountMismatch { outgoing: usize, output: usize },
    #[error("incoming buffer channel count {incoming} does not match output {output}")]
    IncomingChannelMismatch { incoming: usize, output: usize },
    #[error("incoming buffer frame count {incoming} is smaller than block frames {expected}")]
    IncomingFrameMismatch { incoming: usize, expected: usize },
}

/// Read-only view of planar `f32` audio (`1..=16` channels, equal frame count per plane).
#[derive(Debug, Clone, Copy)]
pub struct PlanarView<'a> {
    planes: &'a [&'a [f32]],
    frames: usize,
}

impl<'a> PlanarView<'a> {
    pub fn new(planes: &'a [&'a [f32]]) -> Result<Self, CrossfadeError> {
        let ch = planes.len();
        if ch == 0 || ch > MAX_CHANNELS {
            return Err(CrossfadeError::InvalidChannelCount(ch));
        }
        let frames = planes.first().map_or(0, |p| p.len());
        for plane in planes {
            if plane.len() != frames {
                return Err(CrossfadeError::MismatchedPlaneLength { expected: frames });
            }
        }
        Ok(Self { planes, frames })
    }

    #[inline]
    pub fn channels(&self) -> usize {
        self.planes.len()
    }

    #[inline]
    pub fn frames(&self) -> usize {
        self.frames
    }

    #[inline]
    pub fn planes(&self) -> &'a [&'a [f32]] {
        self.planes
    }
}

/// Mutable view of planar `f32` audio (`1..=16` channels, equal frame count per plane).
#[derive(Debug)]
pub struct PlanarViewMut<'a, 'b> {
    planes: &'a mut [&'b mut [f32]],
    frames: usize,
}

impl<'a, 'b> PlanarViewMut<'a, 'b> {
    pub fn new(planes: &'a mut [&'b mut [f32]]) -> Result<Self, CrossfadeError> {
        let ch = planes.len();
        if ch == 0 || ch > MAX_CHANNELS {
            return Err(CrossfadeError::InvalidChannelCount(ch));
        }
        let frames = planes.first().map_or(0, |p| p.len());
        for plane in planes.iter() {
            if plane.len() != frames {
                return Err(CrossfadeError::MismatchedPlaneLength { expected: frames });
            }
        }
        Ok(Self { planes, frames })
    }

    #[inline]
    pub fn channels(&self) -> usize {
        self.planes.len()
    }

    #[inline]
    pub fn frames(&self) -> usize {
        self.frames
    }

    #[inline]
    pub fn planes_mut(&mut self) -> &mut [&'b mut [f32]] {
        self.planes
    }
}

/// Frame-aligned incoming track B audio slice paired with the number of valid
/// frames decoded from Deck B's SPSC ring buffer for this callback block.
#[derive(Debug, Clone, Copy)]
pub struct IncomingSlice<'a> {
    pub audio: PlanarView<'a>,
    /// Number of valid incoming frames populated starting at the block's
    /// [`IncomingDemand::block_offset`]. If fewer than [`IncomingDemand::frames_needed`],
    /// the mixer degrades smoothly without clicking or reading stale samples.
    pub available_frames: usize,
}

/// Exact number of Deck B frames needed for the next callback block of `block_frames`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct IncomingDemand {
    /// Sample index inside the callback block where Track B begins contributing.
    pub block_offset: usize,
    /// Number of Track B frames to pop from Deck B's SPSC ring buffer.
    pub frames_needed: usize,
}

/// Configuration for [`CrossfadeMixer`].
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct MixerConfig {
    pub sample_rate_hz: u32,
    pub channels: usize,
    pub limiter: LimiterConfig,
    /// Optional 0-based LFE channel index (e.g. `Some(3)` for SMPTE/AAudio 5.1 / 7.1 / 7.1.4).
    /// When set, the LFE plane bypasses the LR4 crossover and follows [`LfePolicy`].
    pub lfe_channel_index: Option<usize>,
}

impl Default for MixerConfig {
    fn default() -> Self {
        Self {
            sample_rate_hz: 48_000,
            channels: 2,
            limiter: LimiterConfig::default(),
            lfe_channel_index: None,
        }
    }
}

impl MixerConfig {
    pub fn new(sample_rate_hz: u32, channels: usize) -> Result<Self, CrossfadeError> {
        if !(8_000..=384_000).contains(&sample_rate_hz) {
            return Err(CrossfadeError::InvalidSampleRate(sample_rate_hz));
        }
        if channels == 0 || channels > MAX_CHANNELS {
            return Err(CrossfadeError::InvalidChannelCount(channels));
        }
        Ok(Self {
            sample_rate_hz,
            channels,
            limiter: LimiterConfig::default(),
            lfe_channel_index: None,
        })
    }

    pub const fn with_lfe_channel(mut self, lfe_channel_index: Option<usize>) -> Self {
        self.lfe_channel_index = lfe_channel_index;
        self
    }
}

/// Summary returned after processing one audio callback block.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct MixBlockResult {
    pub state: TransitionState,
    pub frames_processed: usize,
    pub fade_started_in_block: bool,
    pub fade_completed_in_block: bool,
    pub incoming_underrun_detected: bool,
    pub non_finite_sanitized: u64,
}

/// Per-frame scalar gains computed once per frame and shared identically across all channels.
#[derive(Debug, Clone, Copy, Default)]
struct FrameBandGains {
    high_out: f32,
    high_in: f32,
    low_out: f32,
    low_in: f32,
    lfe_out: f32,
    lfe_in: f32,
    mono_blend: f32,
}

/// Real-time planar `f32` equal-power crossfade engine.
///
/// Preallocates all internal state once in [`CrossfadeMixer::new`]; subsequent
/// calls to [`CrossfadeMixer::process_planar`], [`CrossfadeMixer::reconfigure`],
/// and control methods perform zero heap allocations.
pub struct CrossfadeMixer {
    sample_rate_hz: u32,
    channels: usize,
    lfe_channel_index: Option<usize>,
    state: TransitionState,
    plan: TransitionPlan,
    cursor_out_frame: u64,
    elapsed_in_frames: u64,
    phasor: PhasorGainEvaluator,
    norm_out: SmoothedGain,
    norm_in: SmoothedGain,
    pause_env: SmoothedGain,
    abort_env: SmoothedGain,
    paused: bool,
    aborting: bool,
    underrun_degrading: bool,
    underrun_out_env: SmoothedGain,
    underrun_in_env: SmoothedGain,
    premature_eof_active: bool,
    premature_eof_reported: bool,
    premature_eof_env: SmoothedGain,
    fast_skip_out_scale: f64,
    lr4_out: MultiChannelLr4,
    lr4_in: MultiChannelLr4,
    lr4_out_warm: bool,
    limiter: MixLimiter,
}

impl CrossfadeMixer {
    /// Creates a new mixer off the audio thread, preallocating all fixed buffers.
    pub fn new(config: MixerConfig) -> Result<Self, CrossfadeError> {
        if !(8_000..=384_000).contains(&config.sample_rate_hz) {
            return Err(CrossfadeError::InvalidSampleRate(config.sample_rate_hz));
        }
        if config.channels == 0 || config.channels > MAX_CHANNELS {
            return Err(CrossfadeError::InvalidChannelCount(config.channels));
        }
        let lfe = config.lfe_channel_index.filter(|&idx| idx < config.channels);
        Ok(Self {
            sample_rate_hz: config.sample_rate_hz,
            channels: config.channels,
            lfe_channel_index: lfe,
            state: TransitionState::Idle,
            plan: TransitionPlan::default(),
            cursor_out_frame: 0,
            elapsed_in_frames: 0,
            phasor: PhasorGainEvaluator::new(CurveLaw::EqualPower, 0),
            norm_out: SmoothedGain::new(1.0),
            norm_in: SmoothedGain::new(1.0),
            pause_env: SmoothedGain::new(1.0),
            abort_env: SmoothedGain::new(1.0),
            paused: false,
            aborting: false,
            underrun_degrading: false,
            underrun_out_env: SmoothedGain::new(1.0),
            underrun_in_env: SmoothedGain::new(1.0),
            premature_eof_active: false,
            premature_eof_reported: false,
            premature_eof_env: SmoothedGain::new(1.0),
            fast_skip_out_scale: 1.0,
            lr4_out: MultiChannelLr4::new(DEFAULT_CROSSOVER_HZ, config.sample_rate_hz),
            lr4_in: MultiChannelLr4::new(DEFAULT_CROSSOVER_HZ, config.sample_rate_hz),
            lr4_out_warm: false,
            limiter: MixLimiter::new(config.sample_rate_hz, config.limiter),
        })
    }

    /// Reconfigures sample rate, channel count, LFE index, or limiter settings without allocating.
    /// Aborts any active fade cleanly and flushes crossover and limiter delay state.
    pub fn reconfigure(&mut self, config: MixerConfig) -> Result<(), CrossfadeError> {
        if !(8_000..=384_000).contains(&config.sample_rate_hz) {
            return Err(CrossfadeError::InvalidSampleRate(config.sample_rate_hz));
        }
        if config.channels == 0 || config.channels > MAX_CHANNELS {
            return Err(CrossfadeError::InvalidChannelCount(config.channels));
        }
        self.sample_rate_hz = config.sample_rate_hz;
        self.channels = config.channels;
        self.lfe_channel_index = config.lfe_channel_index.filter(|&idx| idx < config.channels);
        self.lr4_out
            .configure(self.lr4_out.crossover_hz(), config.sample_rate_hz);
        self.lr4_in
            .configure(self.lr4_in.crossover_hz(), config.sample_rate_hz);
        self.limiter.reconfigure(config.sample_rate_hz, config.limiter);
        self.reset_to_idle(0, self.norm_out.target());
        Ok(())
    }

    #[inline]
    pub fn state(&self) -> TransitionState {
        self.state
    }

    #[inline]
    pub fn cursor_out_frame(&self) -> u64 {
        self.cursor_out_frame
    }

    #[inline]
    pub fn active_plan(&self) -> TransitionPlan {
        self.plan
    }

    #[inline]
    pub fn latency_frames(&self) -> usize {
        self.limiter.latency_frames()
    }

    #[inline]
    pub fn is_paused(&self) -> bool {
        self.paused
    }

    #[inline]
    pub fn fade_progress_f64(&self) -> f64 {
        match self.state {
            TransitionState::Idle | TransitionState::Armed | TransitionState::Aborted => 0.0,
            TransitionState::Fading => self.phasor.progress_f64(),
            TransitionState::Completed => 1.0,
        }
    }

    /// Polls a [`PlanConsumer`] for any newly published plan or control command
    /// without blocking or allocating. Call at the top of the audio callback.
    pub fn sync_from_consumer(&mut self, consumer: &mut PlanConsumer) {
        if let Some(plan) = consumer.poll_plan() {
            self.arm_plan(plan);
        }
        if let Some(cmd) = consumer.poll_command() {
            match cmd {
                ControlCommand::Pause => self.request_pause(),
                ControlCommand::Resume => self.request_resume(),
                ControlCommand::Abort => self.request_abort(),
                ControlCommand::FastSkip { duration_ms } => {
                    self.trigger_fast_skip(duration_ms, self.plan.gain_in_db);
                }
                ControlCommand::AcknowledgeCompleted => {
                    self.acknowledge_completed_and_promote();
                }
            }
        }
    }

    /// Sets the current outgoing track normalization gain smoothly (e.g. on track start).
    pub fn set_outgoing_loudness_db(&mut self, gain_db: f32, snap: bool) {
        let lin = db_to_linear_f64(f64::from(gain_db));
        if snap {
            self.norm_out.snap(lin);
        } else {
            self.norm_out.set_target(lin, self.norm_smooth_frames());
        }
    }

    /// Arms a new [`TransitionPlan`]. Transitions `Idle -> Armed` (or replaces an
    /// already `Armed` plan before fade start). Ignored if a fade is already mid-flight
    /// to avoid mid-fade discontinuities unless explicitly aborted first.
    pub fn arm_plan(&mut self, plan: TransitionPlan) {
        if self.state == TransitionState::Fading {
            return;
        }
        self.plan = plan;
        self.elapsed_in_frames = 0;
        self.underrun_degrading = false;
        self.underrun_out_env.snap(1.0);
        self.underrun_in_env.snap(1.0);
        self.premature_eof_active = false;
        self.premature_eof_reported = false;
        self.fast_skip_out_scale = 1.0;
        self.aborting = false;
        self.abort_env.snap(1.0);

        // Configure identical LR4 crossover coefficients on both tracks off the hot loop.
        if let Some(fc) = policy_crossover_hz(plan.low_policy) {
            let prev_fc = self.lr4_out.crossover_hz();
            self.lr4_out.configure(fc, self.sample_rate_hz);
            self.lr4_in.configure(fc, self.sample_rate_hz);
            if !self.lr4_out_warm || (prev_fc - self.lr4_out.crossover_hz()).abs() > 1e-4 {
                self.lr4_out.reset();
            }
            self.lr4_in.reset();
        }

        let target_out = db_to_linear_f64(f64::from(plan.gain_out_db));
        let target_in = db_to_linear_f64(f64::from(plan.gain_in_db));

        // Clamp pre-fade normalization smoothing so `norm_out` has always settled
        // to exact target loudness by `start_frame_out` (p = 0).
        let frames_until_start = plan.start_frame_out.saturating_sub(self.cursor_out_frame);
        if frames_until_start == 0 {
            self.norm_out.snap(target_out);
        } else {
            let ramp = self
                .norm_smooth_frames()
                .min(frames_until_start.min(u64::from(u32::MAX)) as u32);
            self.norm_out.set_target(target_out, ramp);
        }
        self.norm_in.snap(target_in);
        self.state = TransitionState::Armed;
    }

    /// Resets playback cursor and state cleanly to `Idle` (used after seek/stop/reset).
    pub fn reset_to_idle(&mut self, cursor_out_frame: u64, outgoing_gain_lin: f64) {
        self.state = TransitionState::Idle;
        self.cursor_out_frame = cursor_out_frame;
        self.elapsed_in_frames = 0;
        self.phasor.reset(CurveLaw::EqualPower, 0);
        self.norm_out.snap(outgoing_gain_lin);
        self.norm_in.snap(1.0);
        self.pause_env.snap(1.0);
        self.abort_env.snap(1.0);
        self.paused = false;
        self.aborting = false;
        self.underrun_degrading = false;
        self.underrun_out_env.snap(1.0);
        self.underrun_in_env.snap(1.0);
        self.premature_eof_active = false;
        self.premature_eof_reported = false;
        self.premature_eof_env.snap(1.0);
        self.fast_skip_out_scale = 1.0;
        self.lr4_out.reset();
        self.lr4_in.reset();
        self.lr4_out_warm = false;
        self.limiter.flush();
    }

    /// Promotes completed Deck B to primary Deck A seamlessly without gain steps
    /// or LR4 state resets.
    pub fn acknowledge_completed_and_promote(&mut self) {
        if self.state != TransitionState::Completed {
            return;
        }
        let promoted_gain = self.norm_in.current();
        let promoted_cursor = self.plan.start_frame_in.saturating_add(self.elapsed_in_frames);
        let was_split = policy_crossover_hz(self.plan.low_policy).is_some();
        if was_split {
            self.lr4_out = self.lr4_in;
            self.lr4_in.reset();
            self.lr4_out_warm = true;
        } else {
            self.lr4_out_warm = false;
        }
        self.state = TransitionState::Idle;
        self.cursor_out_frame = promoted_cursor;
        self.elapsed_in_frames = 0;
        self.norm_out.snap(promoted_gain);
        self.norm_in.snap(1.0);
        self.underrun_degrading = false;
        self.premature_eof_active = false;
        self.fast_skip_out_scale = 1.0;
    }

    /// Smoothly ramps output to silence (~10 ms) and freezes fade progress.
    pub fn request_pause(&mut self) {
        if !self.paused {
            self.paused = true;
            self.pause_env.set_target(0.0, self.micro_fade_frames());
        }
    }

    /// Unfreezes fade progress and ramps output back up (~10 ms).
    pub fn request_resume(&mut self) {
        if self.paused {
            self.paused = false;
            self.pause_env.set_target(1.0, self.micro_fade_frames());
        }
    }

    /// Smoothly ramps output to silence (~10 ms) and transitions to `Aborted`
    /// (used for seek, stop, sample-rate change, or channel-layout change).
    pub fn request_abort(&mut self) {
        if self.state == TransitionState::Aborted {
            return;
        }
        self.aborting = true;
        self.abort_env.set_target(0.0, self.micro_fade_frames());
    }

    /// Triggers a click-free fast crossfade (`300..=800 ms`) when the user skips
    /// next/previous during playback or mid-fade.
    pub fn trigger_fast_skip(&mut self, duration_ms: u16, next_gain_in_db: f32) {
        let clamped_ms = duration_ms.clamp(MIN_FAST_SKIP_MS, MAX_FAST_SKIP_MS);
        let fast_frames = ((f64::from(self.sample_rate_hz) * f64::from(clamped_ms)) / 1000.0)
            .round()
            .max(2.0) as u64;

        // Preserve current outgoing amplitude at the exact skip instant so no step occurs.
        self.fast_skip_out_scale = if self.state == TransitionState::Fading {
            let p = self.phasor.progress_f64();
            let (cur_out_curve, _) = crate::gain::eval_curve_exact_f64(self.plan.curve, p);
            cur_out_curve.clamp(0.0, 1.0)
        } else {
            1.0
        };

        self.plan.start_frame_out = self.cursor_out_frame;
        self.plan.len_frames = fast_frames;
        self.plan.curve = CurveLaw::EqualPower;
        self.plan.low_policy = LowBandPolicy::FullBand;
        self.plan.gain_in_db = next_gain_in_db;
        self.plan.skip_crossfade = false;
        self.elapsed_in_frames = 0;
        self.underrun_degrading = false;
        self.premature_eof_active = false;
        self.aborting = false;
        self.abort_env.snap(1.0);
        self.norm_in.snap(db_to_linear_f64(f64::from(next_gain_in_db)));
        self.phasor.reset(CurveLaw::EqualPower, fast_frames);
        self.state = TransitionState::Fading;
    }

    /// Signals that outgoing Track A has only `remaining_outgoing_frames` left
    /// before EOF (sooner than planned), smoothly accelerating A's fade-out so it
    /// never hard-truncates with a click.
    pub fn notify_outgoing_eof(&mut self, remaining_outgoing_frames: u32) {
        if self.state == TransitionState::Idle
            || self.state == TransitionState::Armed
            || self.state == TransitionState::Fading
        {
            let max_emergency = self.degrade_fade_frames();
            let ramp = remaining_outgoing_frames.clamp(1, max_emergency);
            self.premature_eof_active = true;
            self.premature_eof_reported = false;
            self.premature_eof_env.snap(1.0);
            self.premature_eof_env.set_target(0.0, ramp);
        }
    }

    /// Computes exact Deck B frame demand for an upcoming block of `block_frames`,
    /// allowing the Oboe callback to pop the exact right number of frames from
    /// Deck B's SPSC ring buffer into `incoming[block_offset..block_offset + frames_needed]`.
    pub fn incoming_frames_needed(&self, block_frames: usize) -> IncomingDemand {
        if block_frames == 0 || self.paused || self.state == TransitionState::Aborted {
            return IncomingDemand {
                block_offset: 0,
                frames_needed: 0,
            };
        }
        match self.state {
            TransitionState::Idle | TransitionState::Aborted => IncomingDemand {
                block_offset: 0,
                frames_needed: 0,
            },
            TransitionState::Armed => {
                let end_cursor = self.cursor_out_frame.saturating_add(block_frames as u64);
                if end_cursor <= self.plan.start_frame_out {
                    IncomingDemand {
                        block_offset: 0,
                        frames_needed: 0,
                    }
                } else {
                    let offset = self
                        .plan
                        .start_frame_out
                        .saturating_sub(self.cursor_out_frame)
                        as usize;
                    let clamped_offset = offset.min(block_frames);
                    IncomingDemand {
                        block_offset: clamped_offset,
                        frames_needed: block_frames - clamped_offset,
                    }
                }
            }
            TransitionState::Fading | TransitionState::Completed => IncomingDemand {
                block_offset: 0,
                frames_needed: block_frames,
            },
        }
    }

    /// Processes one planar audio block (`1..=16` channels, any block size including `1..=8192`).
    ///
    /// - Strictly zero heap allocations, zero locks, zero panics, zero slice indexing.
    /// - Handles mid-block `Armed -> Fading` and `Fading -> Completed` boundaries sample-accurately.
    /// - When `LowBandPolicy` is `BassSwap` or `SimpleDelay`, runs identical LR4 crossovers on
    ///   all non-LFE channels and routes the configured LFE channel through its [`LfePolicy`].
    /// - Optionally publishes telemetry to `consumer`.
    pub fn process_planar(
        &mut self,
        outgoing: PlanarView<'_>,
        incoming: Option<IncomingSlice<'_>>,
        output: &mut PlanarViewMut<'_, '_>,
        consumer: Option<&PlanConsumer>,
    ) -> Result<MixBlockResult, CrossfadeError> {
        if outgoing.channels() != self.channels || output.channels() != self.channels {
            return Err(CrossfadeError::ChannelCountMismatch {
                outgoing: outgoing.channels(),
                output: output.channels(),
            });
        }
        let num_frames = outgoing.frames();
        if output.frames() != num_frames {
            return Err(CrossfadeError::FrameCountMismatch {
                outgoing: num_frames,
                output: output.frames(),
            });
        }
        if let Some(inc) = incoming {
            if inc.audio.channels() != self.channels {
                return Err(CrossfadeError::IncomingChannelMismatch {
                    incoming: inc.audio.channels(),
                    output: self.channels,
                });
            }
            if inc.audio.frames() < num_frames {
                return Err(CrossfadeError::IncomingFrameMismatch {
                    incoming: inc.audio.frames(),
                    expected: num_frames,
                });
            }
        }

        let demand = self.incoming_frames_needed(num_frames);
        let available_in = incoming.map_or(0, |inc| inc.available_frames);
        let underrun_in_block = demand.frames_needed > 0 && available_in < demand.frames_needed;
        if underrun_in_block && !self.underrun_degrading {
            self.underrun_degrading = true;
            self.underrun_out_env.snap(1.0);
            self.underrun_out_env
                .set_target(0.0, self.degrade_fade_frames());
            // Smoothly ramp incoming contribution down over whatever valid frames remain
            // in this block (up to 10 ms) so Deck B never terminates with a hard click.
            if available_in > 0 {
                let in_ramp = (available_in.min(u32::MAX as usize) as u32)
                    .min(self.micro_fade_frames())
                    .max(1);
                self.underrun_in_env.snap(1.0);
                self.underrun_in_env.set_target(0.0, in_ramp);
            } else {
                self.underrun_in_env.snap(0.0);
            }
            if let Some(c) = consumer {
                c.record_incoming_underrun();
            }
        }
        if self.premature_eof_active && !self.premature_eof_reported {
            self.premature_eof_reported = true;
            if let Some(c) = consumer {
                c.record_premature_outgoing_eof();
            }
        }

        let valid_in_end = demand.block_offset.saturating_add(available_in).min(num_frames);
        let mut fade_started_in_block = false;
        let mut fade_completed_in_block = false;
        let mut sanitized_total = 0_u64;

        let split_band = policy_crossover_hz(self.plan.low_policy).is_some()
            && matches!(
                self.state,
                TransitionState::Armed | TransitionState::Fading | TransitionState::Completed
            );
        let mono_low_enabled = policy_mono_below_crossover(self.plan.low_policy);

        let mut gains_chunk = [FrameBandGains::default(); CHUNK_FRAMES];

        let mut offset = 0usize;
        while offset < num_frames {
            let chunk_len = (num_frames - offset).min(CHUNK_FRAMES);
            let end = offset + chunk_len;

            // Step 1: Compute per-frame scalar gains ONCE per frame (shared identically
            // across all 1..=16 channels to preserve spatial inter-channel relationships).
            for (local_idx, g_slot) in gains_chunk.iter_mut().take(chunk_len).enumerate() {
                let frame_in_block = offset + local_idx;
                let has_valid_in = incoming.is_some()
                    && frame_in_block >= demand.block_offset
                    && frame_in_block < valid_in_end;

                let (gains, started, completed) = self.step_frame_gains(has_valid_in);
                if started {
                    fade_started_in_block = true;
                }
                if completed {
                    fade_completed_in_block = true;
                }
                *g_slot = gains;
            }

            // Step 2: Mix planar audio via full-band fast path or LR4 split-band path.
            if !split_band {
                sanitized_total += self.mix_chunk_fullband(
                    outgoing,
                    incoming,
                    output,
                    &gains_chunk,
                    offset,
                    end,
                );
            } else {
                self.lr4_out_warm = true;
                sanitized_total += self.mix_chunk_splitband(
                    outgoing,
                    incoming,
                    output,
                    &gains_chunk,
                    offset,
                    end,
                    mono_low_enabled,
                );
            }

            offset = end;
        }

        // Step 3: Multi-channel linked post-mix headroom & peak limiter.
        sanitized_total += self.limiter.process_planar(output.planes_mut(), num_frames);

        // Step 4: Wait-free telemetry publication.
        if let Some(c) = consumer {
            let progress_milli = (self.fade_progress_f64() * 1000.0).round() as u32;
            c.publish_telemetry(self.state, self.plan.plan_id, progress_milli);
            c.record_non_finite_sanitized(sanitized_total);
        }

        Ok(MixBlockResult {
            state: self.state,
            frames_processed: num_frames,
            fade_started_in_block,
            fade_completed_in_block,
            incoming_underrun_detected: underrun_in_block,
            non_finite_sanitized: sanitized_total,
        })
    }

    fn mix_chunk_fullband(
        &self,
        outgoing: PlanarView<'_>,
        incoming: Option<IncomingSlice<'_>>,
        output: &mut PlanarViewMut<'_, '_>,
        gains_chunk: &[FrameBandGains; CHUNK_FRAMES],
        offset: usize,
        end: usize,
    ) -> u64 {
        let mut sanitized = 0_u64;
        match incoming {
            Some(inc) => {
                for ((dst_plane, a_plane), b_plane) in output
                    .planes_mut()
                    .iter_mut()
                    .zip(outgoing.planes().iter())
                    .zip(inc.audio.planes().iter())
                {
                    if let (Some(dst_s), Some(a_s), Some(b_s)) = (
                        dst_plane.get_mut(offset..end),
                        a_plane.get(offset..end),
                        b_plane.get(offset..end),
                    ) {
                        for (((dst, &a_raw), &b_raw), g) in dst_s
                            .iter_mut()
                            .zip(a_s.iter())
                            .zip(b_s.iter())
                            .zip(gains_chunk.iter())
                        {
                            let (a_clean, a_bad) = sanitize_sample(a_raw);
                            let (b_clean, b_bad) = sanitize_sample(b_raw);
                            if a_bad {
                                sanitized += 1;
                            }
                            if b_bad {
                                sanitized += 1;
                            }
                            let mixed =
                                flush_denormal(a_clean * g.high_out + b_clean * g.high_in);
                            debug_assert!(mixed.is_finite());
                            *dst = mixed;
                        }
                    }
                }
            }
            None => {
                for (dst_plane, a_plane) in output
                    .planes_mut()
                    .iter_mut()
                    .zip(outgoing.planes().iter())
                {
                    if let (Some(dst_s), Some(a_s)) =
                        (dst_plane.get_mut(offset..end), a_plane.get(offset..end))
                    {
                        for ((dst, &a_raw), g) in
                            dst_s.iter_mut().zip(a_s.iter()).zip(gains_chunk.iter())
                        {
                            let (a_clean, a_bad) = sanitize_sample(a_raw);
                            if a_bad {
                                sanitized += 1;
                            }
                            let mixed = flush_denormal(a_clean * g.high_out);
                            debug_assert!(mixed.is_finite());
                            *dst = mixed;
                        }
                    }
                }
            }
        }
        sanitized
    }

    #[allow(clippy::too_many_arguments)]
    fn mix_chunk_splitband(
        &mut self,
        outgoing: PlanarView<'_>,
        incoming: Option<IncomingSlice<'_>>,
        output: &mut PlanarViewMut<'_, '_>,
        gains_chunk: &[FrameBandGains; CHUNK_FRAMES],
        offset: usize,
        end: usize,
        mono_low_enabled: bool,
    ) -> u64 {
        let mut sanitized = 0_u64;
        let lfe_idx = self.lfe_channel_index;
        let couple_front_lr = mono_low_enabled
            && self.channels >= 2
            && lfe_idx != Some(0)
            && lfe_idx != Some(1);

        let mut dst_iter = output.planes_mut().iter_mut();
        let mut a_iter = outgoing.planes().iter();
        let mut b_iter = incoming.map(|inc| inc.audio.planes().iter());
        let mut lr_a_iter = self.lr4_out.channels_mut().iter_mut();
        let mut lr_b_iter = self.lr4_in.channels_mut().iter_mut();

        let mut start_ch = 0usize;

        // Coupled front L/R path when optional mono-below-crossover summing is enabled.
        if couple_front_lr {
            if let (
                Some(dst_l_plane),
                Some(dst_r_plane),
                Some(a_l_plane),
                Some(a_r_plane),
                Some(lr_a_l),
                Some(lr_a_r),
                Some(lr_b_l),
                Some(lr_b_r),
            ) = (
                dst_iter.next(),
                dst_iter.next(),
                a_iter.next(),
                a_iter.next(),
                lr_a_iter.next(),
                lr_a_iter.next(),
                lr_b_iter.next(),
                lr_b_iter.next(),
            ) {
                let b_pair = b_iter.as_mut().and_then(|it| Some((it.next()?, it.next()?)));

                if let (Some(dst_l), Some(dst_r), Some(a_l), Some(a_r)) = (
                    dst_l_plane.get_mut(offset..end),
                    dst_r_plane.get_mut(offset..end),
                    a_l_plane.get(offset..end),
                    a_r_plane.get(offset..end),
                ) {
                    match b_pair.and_then(|(bl, br)| Some((bl.get(offset..end)?, br.get(offset..end)?)))
                    {
                        Some((b_l, b_r)) => {
                            for ((((dl, dr), (&al_raw, &ar_raw)), (&bl_raw, &br_raw)), g) in dst_l
                                .iter_mut()
                                .zip(dst_r.iter_mut())
                                .zip(a_l.iter().zip(a_r.iter()))
                                .zip(b_l.iter().zip(b_r.iter()))
                                .zip(gains_chunk.iter())
                            {
                                let (al, bad0) = sanitize_sample(al_raw);
                                let (ar, bad1) = sanitize_sample(ar_raw);
                                let (bl, bad2) = sanitize_sample(bl_raw);
                                let (br, bad3) = sanitize_sample(br_raw);
                                sanitized += u64::from(bad0)
                                    + u64::from(bad1)
                                    + u64::from(bad2)
                                    + u64::from(bad3);

                                let (low_al, high_al) = lr_a_l.split(al);
                                let (low_ar, high_ar) = lr_a_r.split(ar);
                                let (low_bl, high_bl) = lr_b_l.split(bl);
                                let (low_br, high_br) = lr_b_r.split(br);

                                let low_l = low_al * g.low_out + low_bl * g.low_in;
                                let low_r = low_ar * g.low_out + low_br * g.low_in;
                                let mid_low = 0.5 * (low_l + low_r);
                                let eff_low_l = low_l + (mid_low - low_l) * g.mono_blend;
                                let eff_low_r = low_r + (mid_low - low_r) * g.mono_blend;

                                let out_l = flush_denormal(
                                    high_al * g.high_out + high_bl * g.high_in + eff_low_l,
                                );
                                let out_r = flush_denormal(
                                    high_ar * g.high_out + high_br * g.high_in + eff_low_r,
                                );
                                debug_assert!(out_l.is_finite() && out_r.is_finite());
                                *dl = out_l;
                                *dr = out_r;
                            }
                        }
                        None => {
                            for (((dl, dr), (&al_raw, &ar_raw)), g) in dst_l
                                .iter_mut()
                                .zip(dst_r.iter_mut())
                                .zip(a_l.iter().zip(a_r.iter()))
                                .zip(gains_chunk.iter())
                            {
                                let (al, bad0) = sanitize_sample(al_raw);
                                let (ar, bad1) = sanitize_sample(ar_raw);
                                sanitized += u64::from(bad0) + u64::from(bad1);

                                let (low_al, high_al) = lr_a_l.split(al);
                                let (low_ar, high_ar) = lr_a_r.split(ar);

                                let low_l = low_al * g.low_out;
                                let low_r = low_ar * g.low_out;
                                let mid_low = 0.5 * (low_l + low_r);
                                let eff_low_l = low_l + (mid_low - low_l) * g.mono_blend;
                                let eff_low_r = low_r + (mid_low - low_r) * g.mono_blend;

                                let out_l = flush_denormal(high_al * g.high_out + eff_low_l);
                                let out_r = flush_denormal(high_ar * g.high_out + eff_low_r);
                                debug_assert!(out_l.is_finite() && out_r.is_finite());
                                *dl = out_l;
                                *dr = out_r;
                            }
                        }
                    }
                }
                start_ch = 2;
            }
        }

        // Remaining channels (or all channels when mono-below-crossover is disabled).
        for (rel_idx, (((dst_plane, a_plane), lr_a), lr_b)) in dst_iter
            .zip(a_iter)
            .zip(lr_a_iter)
            .zip(lr_b_iter)
            .enumerate()
        {
            let ch = start_ch + rel_idx;
            let b_plane_opt = b_iter.as_mut().and_then(Iterator::next);
            let is_lfe = lfe_idx == Some(ch);

            if let (Some(dst_s), Some(a_s)) =
                (dst_plane.get_mut(offset..end), a_plane.get(offset..end))
            {
                match b_plane_opt.and_then(|bp| bp.get(offset..end)) {
                    Some(b_s) => {
                        if is_lfe {
                            // LFE channel bypasses the LR4 crossover and follows LfePolicy directly.
                            for (((dst, &a_raw), &b_raw), g) in dst_s
                                .iter_mut()
                                .zip(a_s.iter())
                                .zip(b_s.iter())
                                .zip(gains_chunk.iter())
                            {
                                let (a_clean, a_bad) = sanitize_sample(a_raw);
                                let (b_clean, b_bad) = sanitize_sample(b_raw);
                                sanitized += u64::from(a_bad) + u64::from(b_bad);
                                let mixed =
                                    flush_denormal(a_clean * g.lfe_out + b_clean * g.lfe_in);
                                debug_assert!(mixed.is_finite());
                                *dst = mixed;
                            }
                        } else {
                            for (((dst, &a_raw), &b_raw), g) in dst_s
                                .iter_mut()
                                .zip(a_s.iter())
                                .zip(b_s.iter())
                                .zip(gains_chunk.iter())
                            {
                                let (a_clean, a_bad) = sanitize_sample(a_raw);
                                let (b_clean, b_bad) = sanitize_sample(b_raw);
                                sanitized += u64::from(a_bad) + u64::from(b_bad);

                                let (low_a, high_a) = lr_a.split(a_clean);
                                let (low_b, high_b) = lr_b.split(b_clean);
                                let mixed = flush_denormal(
                                    high_a * g.high_out
                                        + high_b * g.high_in
                                        + low_a * g.low_out
                                        + low_b * g.low_in,
                                );
                                debug_assert!(mixed.is_finite());
                                *dst = mixed;
                            }
                        }
                    }
                    None => {
                        if is_lfe {
                            for ((dst, &a_raw), g) in
                                dst_s.iter_mut().zip(a_s.iter()).zip(gains_chunk.iter())
                            {
                                let (a_clean, a_bad) = sanitize_sample(a_raw);
                                sanitized += u64::from(a_bad);
                                let mixed = flush_denormal(a_clean * g.lfe_out);
                                debug_assert!(mixed.is_finite());
                                *dst = mixed;
                            }
                        } else {
                            for ((dst, &a_raw), g) in
                                dst_s.iter_mut().zip(a_s.iter()).zip(gains_chunk.iter())
                            {
                                let (a_clean, a_bad) = sanitize_sample(a_raw);
                                sanitized += u64::from(a_bad);
                                let (low_a, high_a) = lr_a.split(a_clean);
                                let mixed =
                                    flush_denormal(high_a * g.high_out + low_a * g.low_out);
                                debug_assert!(mixed.is_finite());
                                *dst = mixed;
                            }
                        }
                    }
                }
            }
        }

        sanitized
    }

    #[inline]
    fn step_frame_gains(&mut self, has_valid_in: bool) -> (FrameBandGains, bool, bool) {
        let mut started = false;
        let mut completed = false;

        // Abort ramp handling: smoothly ramp to 0 then hold Aborted silence.
        if self.state == TransitionState::Aborted {
            return (FrameBandGains::default(), false, false);
        }
        let abort_scale = if self.aborting {
            let env = self.abort_env.next_f64();
            if !self.abort_env.is_ramping() && env <= 0.0 {
                self.state = TransitionState::Aborted;
                self.aborting = false;
                return (FrameBandGains::default(), false, false);
            }
            env
        } else {
            1.0
        };

        // Pause ramp-and-freeze handling: ramp output to 0 over 10 ms, freeze cursor & phasor.
        let pause_scale = self.pause_env.next_f64();
        if self.paused && !self.pause_env.is_ramping() && pause_scale <= 0.0 {
            return (FrameBandGains::default(), false, false);
        }
        let master_env = abort_scale * pause_scale;

        // Armed -> Fading / Completed boundary check (exact sample trigger).
        if self.state == TransitionState::Armed && self.cursor_out_frame >= self.plan.start_frame_out
        {
            if self.plan.skip_crossfade || self.plan.len_frames == 0 {
                self.state = TransitionState::Completed;
                completed = true;
            } else {
                // Ensure pre-mix normalization gains are exact at fade entry.
                let target_out = self.norm_out.target();
                if !self.norm_out.is_ramping() {
                    self.norm_out.snap(target_out);
                }
                self.phasor.reset(self.plan.curve, self.plan.len_frames);
                self.state = TransitionState::Fading;
                started = true;
            }
        }

        let norm_out_lin = self.norm_out.next_f64();
        let norm_in_lin = self.norm_in.next_f64();
        let eof_scale = if self.premature_eof_active {
            self.premature_eof_env.next_f64()
        } else {
            1.0
        };
        let out_common = norm_out_lin * self.fast_skip_out_scale * master_env * eof_scale;
        let in_common = norm_in_lin * master_env;

        let gains = match self.state {
            TransitionState::Idle | TransitionState::Armed => {
                if !self.paused {
                    self.cursor_out_frame = self.cursor_out_frame.saturating_add(1);
                }
                let g_out = flush_denormal((norm_out_lin * master_env * eof_scale) as f32);
                FrameBandGains {
                    high_out: g_out,
                    high_in: 0.0,
                    low_out: g_out,
                    low_in: 0.0,
                    lfe_out: g_out,
                    lfe_in: 0.0,
                    mono_blend: 0.0,
                }
            }
            TransitionState::Fading => {
                if self.underrun_degrading && !has_valid_in {
                    // Graceful underrun degradation: fade outgoing down over ~150 ms instead of glitching.
                    let deg = self.underrun_out_env.next_f64();
                    if !self.paused {
                        self.cursor_out_frame = self.cursor_out_frame.saturating_add(1);
                    }
                    if !self.underrun_out_env.is_ramping() && deg <= 0.0 {
                        self.state = TransitionState::Completed;
                        completed = true;
                    }
                    let g_out = flush_denormal((out_common * deg) as f32);
                    FrameBandGains {
                        high_out: g_out,
                        high_in: 0.0,
                        low_out: g_out,
                        low_in: 0.0,
                        lfe_out: g_out,
                        lfe_in: 0.0,
                        mono_blend: 0.0,
                    }
                } else {
                    let cur_fade_frame = self.phasor.frame_idx();
                    let fade_len = self.phasor.len_frames();
                    let high_pair = if self.paused {
                        let p = self.phasor.progress_f64();
                        crate::gain::eval_curve_exact_f64(self.plan.curve, p)
                    } else {
                        let gp = self.phasor.next_pair();
                        self.cursor_out_frame = self.cursor_out_frame.saturating_add(1);
                        self.elapsed_in_frames = self.elapsed_in_frames.saturating_add(1);
                        if self.phasor.is_finished() {
                            self.state = TransitionState::Completed;
                            self.fast_skip_out_scale = 1.0;
                            completed = true;
                        }
                        (f64::from(gp.out), f64::from(gp.in_))
                    };

                    let low_pair: LowBandGainPair = eval_low_band_gains(
                        self.plan.low_policy,
                        cur_fade_frame,
                        fade_len,
                        self.sample_rate_hz,
                        high_pair.0,
                        high_pair.1,
                    );
                    let lfe_pair = eval_lfe_gains(
                        policy_lfe(self.plan.low_policy),
                        cur_fade_frame,
                        fade_len,
                        self.sample_rate_hz,
                        high_pair.0,
                        high_pair.1,
                        low_pair,
                    );
                    let mono_blend = eval_mono_blend(
                        policy_mono_below_crossover(self.plan.low_policy),
                        cur_fade_frame,
                        fade_len,
                        self.sample_rate_hz,
                    );

                    let in_health = if self.underrun_degrading {
                        self.underrun_in_env.next_f64()
                    } else {
                        1.0
                    };
                    let in_scale = if has_valid_in {
                        in_common * in_health
                    } else {
                        0.0
                    };

                    FrameBandGains {
                        high_out: flush_denormal((high_pair.0 * out_common) as f32),
                        high_in: flush_denormal((high_pair.1 * in_scale) as f32),
                        low_out: flush_denormal((low_pair.out * out_common) as f32),
                        low_in: flush_denormal((low_pair.in_ * in_scale) as f32),
                        lfe_out: flush_denormal((lfe_pair.out * out_common) as f32),
                        lfe_in: flush_denormal((lfe_pair.in_ * in_scale) as f32),
                        mono_blend,
                    }
                }
            }
            TransitionState::Completed => {
                if !self.paused && has_valid_in {
                    self.elapsed_in_frames = self.elapsed_in_frames.saturating_add(1);
                }
                let g_in = if has_valid_in {
                    flush_denormal(in_common as f32)
                } else {
                    0.0
                };
                FrameBandGains {
                    high_out: 0.0,
                    high_in: g_in,
                    low_out: 0.0,
                    low_in: g_in,
                    lfe_out: 0.0,
                    lfe_in: g_in,
                    mono_blend: 0.0,
                }
            }
            TransitionState::Aborted => FrameBandGains::default(),
        };

        debug_assert!(
            gains.high_out.is_finite()
                && gains.high_in.is_finite()
                && gains.low_out.is_finite()
                && gains.low_in.is_finite()
                && gains.lfe_out.is_finite()
                && gains.lfe_in.is_finite()
        );
        (gains, started, completed)
    }

    #[inline]
    fn micro_fade_frames(&self) -> u32 {
        ((f64::from(self.sample_rate_hz) * MICRO_FADE_MS) / 1000.0)
            .round()
            .max(1.0) as u32
    }

    #[inline]
    fn norm_smooth_frames(&self) -> u32 {
        ((f64::from(self.sample_rate_hz) * NORM_SMOOTH_MS) / 1000.0)
            .round()
            .max(1.0) as u32
    }

    #[inline]
    fn degrade_fade_frames(&self) -> u32 {
        ((f64::from(self.sample_rate_hz) * UNDERRUN_DEGRADE_MS) / 1000.0)
            .round()
            .max(1.0) as u32
    }
}

#[inline]
fn policy_crossover_hz(policy: LowBandPolicy) -> Option<f32> {
    match policy {
        LowBandPolicy::FullBand => None,
        LowBandPolicy::BassSwap { crossover_hz, .. }
        | LowBandPolicy::SimpleDelay { crossover_hz, .. } => Some(crossover_hz),
    }
}

#[inline]
fn policy_mono_below_crossover(policy: LowBandPolicy) -> bool {
    match policy {
        LowBandPolicy::FullBand => false,
        LowBandPolicy::BassSwap {
            mono_below_crossover,
            ..
        }
        | LowBandPolicy::SimpleDelay {
            mono_below_crossover,
            ..
        } => mono_below_crossover,
    }
}

#[inline]
fn policy_lfe(policy: LowBandPolicy) -> LfePolicy {
    match policy {
        LowBandPolicy::FullBand => LfePolicy::FollowCurve,
        LowBandPolicy::BassSwap { lfe_policy, .. }
        | LowBandPolicy::SimpleDelay { lfe_policy, .. } => lfe_policy,
    }
}
