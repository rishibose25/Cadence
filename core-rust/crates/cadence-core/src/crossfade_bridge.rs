//! Non-RT UniFFI & C-ABI control-plane bridge connecting Android Kotlin to
//! `cadence_crossfade` (`plan_transition`, `PlanTripleBuffer`, `SpatialOutputMode`).
//!
//! # Threading Invariant (R5)
//! Every function in this module executes strictly on non-RT threads (Android
//! Binder/Coroutine worker threads). Audio-thread communication happens solely
//! via the lock-free `PlanTripleBuffer` (`PlanPublisher` -> `PlanConsumer`) and
//! atomic `RtTelemetrySnapshot` reads — NEVER locking on the audio callback.

use std::collections::{HashMap, VecDeque};
use std::sync::{Mutex, OnceLock};

use cadence_crossfade::{
    clamp_crossover_hz, plan_transition, ChannelLayout, ControlCommand, CrossfadeSettings,
    CurveLaw, LfePolicy, LowBandConfig, LowBandMode, LowBandPolicy, PlanConsumer, PlanPublisher,
    PlanRequest, PlanTripleBuffer, PlannedBy, PlannerConfig, SkipReason, SpatialOutputMode,
    TrackFrameInfo, TransitionHints, TransitionState, MAX_CROSSFADE_S, MAX_FAST_SKIP_MS,
    MIN_CROSSFADE_S, MIN_FAST_SKIP_MS,
};
use serde::{Deserialize, Serialize};

use crate::error::CoreError;

const MAX_CACHED_HINTS: usize = 32;

/// User-facing Studio Crossfade settings crossing the Kotlin/UniFFI boundary.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct FfiCrossfadeSettings {
    pub enabled: bool,
    /// User duration in seconds (`3.0..=12.0`).
    pub duration_s: f64,
    /// `"auto"` | `"equal_power"` | `"equal_gain"` | `"compromise_45db"`.
    pub curve_mode: String,
    /// `"auto"` | `"full_band"` | `"bass_swap"` | `"simple_delay"`.
    pub low_band_mode: String,
    /// LR4 crossover frequency in Hz (`100.0..=200.0`, default `150.0`).
    pub crossover_hz: f32,
    /// Optional mono-below-crossover during stereo overlap (default `false`).
    pub mono_below_crossover: bool,
    /// Enable beat-aligned trigger search when both tracks have high tempo confidence.
    pub beat_align_enabled: bool,
    /// Optional bounded `±6%` WSOLA tempo ramp (**off by default**).
    pub tempo_ramp_enabled: bool,
    /// Integrated loudness target in LUFS (default `-14.0`).
    pub target_lufs: f64,
    /// Leading/trailing silence trim threshold in dBFS (default `-60.0`).
    pub silence_trim_dbfs: f32,
    /// Fast fade duration on user skip during active fade (`300..=800 ms`).
    pub fast_skip_fade_ms: u16,
}

impl Default for FfiCrossfadeSettings {
    fn default() -> Self {
        Self {
            enabled: true,
            duration_s: 6.0,
            curve_mode: "auto".to_string(),
            low_band_mode: "auto".to_string(),
            crossover_hz: 150.0,
            mono_below_crossover: false,
            beat_align_enabled: true,
            tempo_ramp_enabled: false,
            target_lufs: -14.0,
            silence_trim_dbfs: -60.0,
            fast_skip_fade_ms: 400,
        }
    }
}

/// Request from Kotlin to plan & arm the upcoming Track A -> Track B transition.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct FfiTransitionPlanRequest {
    pub outgoing_content_id: String,
    pub incoming_content_id: String,
    pub out_total_frames: u64,
    pub in_total_frames: u64,
    pub sample_rate_hz: u32,
    pub out_channels: u32,
    pub in_channels: u32,
    pub is_continuous_mix: bool,
}

/// Diagnostic summary returned to Kotlin after planning & publishing to the RT buffer.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct FfiTransitionPlanSummary {
    pub plan_id: u64,
    pub start_frame_out: u64,
    pub start_frame_in: u64,
    pub len_frames: u64,
    pub skip_crossfade: bool,
    pub skip_reason: Option<String>,
    pub planned_by: String,
    pub curve: String,
    pub low_policy: String,
    pub beat_aligned: bool,
    pub anchor_phase_error_ms: Option<f64>,
    pub duration_shrunk_for_short_track: bool,
    pub gain_out_db: f32,
    pub gain_in_db: f32,
}

/// Control commands forwarded from Android playback lifecycle to the RT mixer.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Enum)]
pub enum FfiCrossfadeControl {
    Pause,
    Resume,
    Abort,
    FastSkip { duration_ms: u16 },
    AcknowledgeCompleted,
}

/// Spatial bus configuration pushed from Android `Spatializer` / `AudioOutputCapabilities`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct FfiSpatialBusConfig {
    pub sample_rate_hz: u32,
    pub output_channels: u32,
    /// True when Android `Spatializer` (API 32+) handles spatial rendering downstream.
    /// When true, Cadence uses `PlatformNativeBed` and NEVER pre-virtualizes.
    pub platform_spatializer_active: bool,
}

/// Atomic telemetry snapshot read lock-free from the audio thread.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct FfiCrossfadeTelemetry {
    pub state: String,
    pub active_plan_id: u64,
    pub fade_progress_milli: u32,
    pub incoming_underruns: u64,
    pub premature_outgoing_eofs: u64,
    pub non_finite_sanitized: u64,
    pub cached_hints_count: u32,
    pub spatial_output_mode: String,
    pub bus_channels: u32,
    pub bus_sample_rate_hz: u32,
}

struct ControlState {
    settings: FfiCrossfadeSettings,
    spatial_mode: SpatialOutputMode,
    bus_layout: ChannelLayout,
    bus_sample_rate_hz: u32,
    hints_cache: HashMap<String, TransitionHints>,
    hints_lru: VecDeque<String>,
    publisher: PlanPublisher,
    /// Held only until an Oboe/AAudio RT callback takes ownership via `take_rt_consumer`.
    rt_consumer: Option<PlanConsumer>,
    next_plan_id: u64,
}

pub struct CrossfadeControlPlane {
    inner: Mutex<ControlState>,
}

static CROSSFADE_CONTROLLER: OnceLock<CrossfadeControlPlane> = OnceLock::new();

pub fn global_crossfade_controller() -> &'static CrossfadeControlPlane {
    CROSSFADE_CONTROLLER.get_or_init(CrossfadeControlPlane::new)
}

impl CrossfadeControlPlane {
    pub fn new() -> Self {
        let (publisher, consumer) = PlanTripleBuffer::split();
        Self {
            inner: Mutex::new(ControlState {
                settings: FfiCrossfadeSettings::default(),
                spatial_mode: SpatialOutputMode::PlatformNativeBed,
                bus_layout: ChannelLayout::Stereo,
                bus_sample_rate_hz: 48_000,
                hints_cache: HashMap::with_capacity(MAX_CACHED_HINTS),
                hints_lru: VecDeque::with_capacity(MAX_CACHED_HINTS),
                publisher,
                rt_consumer: Some(consumer),
                next_plan_id: 1,
            }),
        }
    }

    /// Takes the lock-free `PlanConsumer` once during audio stream initialization.
    pub fn take_rt_consumer(&self) -> Option<PlanConsumer> {
        self.inner
            .lock()
            .ok()
            .and_then(|mut guard| guard.rt_consumer.take())
    }

    pub fn update_settings(&self, mut settings: FfiCrossfadeSettings) -> Result<(), CoreError> {
        settings.duration_s = if settings.duration_s.is_finite() {
            settings.duration_s.clamp(MIN_CROSSFADE_S, MAX_CROSSFADE_S)
        } else {
            6.0
        };
        settings.crossover_hz = clamp_crossover_hz(settings.crossover_hz, 48_000);
        settings.fast_skip_fade_ms = settings
            .fast_skip_fade_ms
            .clamp(MIN_FAST_SKIP_MS, MAX_FAST_SKIP_MS);
        settings.target_lufs = if settings.target_lufs.is_finite() {
            settings.target_lufs.clamp(-30.0, -6.0)
        } else {
            -14.0
        };
        settings.silence_trim_dbfs = if settings.silence_trim_dbfs.is_finite() {
            settings.silence_trim_dbfs.clamp(-90.0, -24.0)
        } else {
            -60.0
        };

        let mut guard = self.lock_state()?;
        guard.settings = settings;
        Ok(())
    }

    pub fn configure_spatial_bus(&self, cfg: FfiSpatialBusConfig) -> Result<(), CoreError> {
        if !(8_000..=384_000).contains(&cfg.sample_rate_hz) {
            return Err(CoreError::InvalidDspConfig {
                detail: format!("unsupported bus sample rate {} Hz", cfg.sample_rate_hz),
            });
        }
        let layout = channel_count_to_layout(cfg.output_channels)?;
        let mode = if cfg.platform_spatializer_active {
            SpatialOutputMode::PlatformNativeBed
        } else {
            SpatialOutputMode::SoftwareVirtualizer
        };

        let mut guard = self.lock_state()?;
        guard.bus_sample_rate_hz = cfg.sample_rate_hz;
        guard.bus_layout = layout;
        guard.spatial_mode = mode;
        Ok(())
    }

    /// Validates versioned Python `TransitionHints` JSON (`schema_version == 1`)
    /// and stores it in the bounded LRU cache keyed by `content_id`.
    pub fn submit_hints_json(&self, raw_json: &str) -> Result<String, CoreError> {
        let hints = TransitionHints::from_json_str(raw_json).map_err(|err| {
            CoreError::Serialization {
                detail: format!("invalid TransitionHints JSON: {err}"),
            }
        })?;
        let content_id = hints.content_id.clone();

        let mut guard = self.lock_state()?;
        if guard.hints_cache.contains_key(&content_id) {
            guard.hints_lru.retain(|id| id != &content_id);
        } else if guard.hints_cache.len() >= MAX_CACHED_HINTS {
            if let Some(evicted) = guard.hints_lru.pop_front() {
                guard.hints_cache.remove(&evicted);
            }
        }
        guard.hints_lru.push_back(content_id.clone());
        guard.hints_cache.insert(content_id.clone(), hints);
        Ok(content_id)
    }

    /// Computes a `TransitionPlan` immediately off-RT (never blocks if hints are
    /// absent — falls back to `PlannedBy::Default`) and publishes it lock-free
    /// into the RT `PlanTripleBuffer`.
    pub fn plan_and_arm_transition(
        &self,
        req: FfiTransitionPlanRequest,
    ) -> Result<FfiTransitionPlanSummary, CoreError> {
        if !(8_000..=384_000).contains(&req.sample_rate_hz) {
            return Err(CoreError::InvalidDspConfig {
                detail: format!("invalid sample_rate_hz: {}", req.sample_rate_hz),
            });
        }
        let out_ch = (req.out_channels as usize).clamp(1, 16);
        let in_ch = (req.in_channels as usize).clamp(1, 16);

        let mut guard = self.lock_state()?;
        let plan_id = guard.next_plan_id;
        guard.next_plan_id = guard.next_plan_id.saturating_add(1).max(1);

        let (settings, planner_cfg) = to_crossfade_configs(&guard.settings);
        let hints_out = guard.hints_cache.get(&req.outgoing_content_id).cloned();
        let hints_in = guard.hints_cache.get(&req.incoming_content_id).cloned();

        let outcome = plan_transition(PlanRequest {
            plan_id,
            out_track: TrackFrameInfo {
                total_frames: req.out_total_frames,
                sample_rate_hz: req.sample_rate_hz,
                channels: out_ch,
                is_continuous_mix: req.is_continuous_mix,
            },
            in_track: TrackFrameInfo {
                total_frames: req.in_total_frames,
                sample_rate_hz: req.sample_rate_hz,
                channels: in_ch,
                is_continuous_mix: req.is_continuous_mix,
            },
            hints_out: hints_out.as_ref(),
            hints_in: hints_in.as_ref(),
            settings,
            config: planner_cfg,
        });

        guard.publisher.publish_plan(outcome.plan);

        Ok(FfiTransitionPlanSummary {
            plan_id: outcome.plan.plan_id,
            start_frame_out: outcome.plan.start_frame_out,
            start_frame_in: outcome.plan.start_frame_in,
            len_frames: outcome.plan.len_frames,
            skip_crossfade: outcome.plan.skip_crossfade,
            skip_reason: outcome.diagnostics.skip_reason.map(skip_reason_label),
            planned_by: match outcome.plan.planned_by {
                PlannedBy::Hints => "hints".to_string(),
                PlannedBy::Default => "default".to_string(),
            },
            curve: curve_label(outcome.plan.curve),
            low_policy: low_policy_label(outcome.plan.low_policy),
            beat_aligned: outcome.diagnostics.beat_aligned,
            anchor_phase_error_ms: outcome.diagnostics.anchor_phase_error_ms,
            duration_shrunk_for_short_track: outcome.diagnostics.duration_shrunk_for_short_track,
            gain_out_db: outcome.plan.gain_out_db,
            gain_in_db: outcome.plan.gain_in_db,
        })
    }

    pub fn send_control(&self, command: FfiCrossfadeControl) -> Result<FfiCrossfadeTelemetry, CoreError> {
        let mut guard = self.lock_state()?;
        let rt_cmd = match command {
            FfiCrossfadeControl::Pause => ControlCommand::Pause,
            FfiCrossfadeControl::Resume => ControlCommand::Resume,
            FfiCrossfadeControl::Abort => ControlCommand::Abort,
            FfiCrossfadeControl::FastSkip { duration_ms } => ControlCommand::FastSkip {
                duration_ms: duration_ms.clamp(MIN_FAST_SKIP_MS, MAX_FAST_SKIP_MS),
            },
            FfiCrossfadeControl::AcknowledgeCompleted => ControlCommand::AcknowledgeCompleted,
        };
        guard.publisher.send_command(rt_cmd);
        Ok(build_telemetry(&guard))
    }

    pub fn telemetry(&self) -> Result<FfiCrossfadeTelemetry, CoreError> {
        let guard = self.lock_state()?;
        Ok(build_telemetry(&guard))
    }

    fn lock_state(&self) -> Result<std::sync::MutexGuard<'_, ControlState>, CoreError> {
        self.inner.lock().map_err(|_| CoreError::InvalidDspConfig {
            detail: "crossfade control mutex poisoned".to_string(),
        })
    }
}

fn channel_count_to_layout(ch: u32) -> Result<ChannelLayout, CoreError> {
    match ch {
        1 => Ok(ChannelLayout::Mono),
        2 => Ok(ChannelLayout::Stereo),
        4 => Ok(ChannelLayout::Quad),
        6 => Ok(ChannelLayout::Surround51),
        8 => Ok(ChannelLayout::Surround71),
        12 => Ok(ChannelLayout::Bed714),
        n @ 1..=16 => Ok(ChannelLayout::Custom(n as usize)),
        other => Err(CoreError::InvalidDspConfig {
            detail: format!("unsupported channel count {other}; must be in 1..=16"),
        }),
    }
}

fn to_crossfade_configs(ffi: &FfiCrossfadeSettings) -> (CrossfadeSettings, PlannerConfig) {
    let curve_override = match ffi.curve_mode.as_str() {
        "equal_power" => Some(CurveLaw::EqualPower),
        "equal_gain" => Some(CurveLaw::EqualGain),
        "compromise_45db" => Some(CurveLaw::Compromise45Db),
        _ => None,
    };
    let low_mode = match ffi.low_band_mode.as_str() {
        "full_band" => LowBandMode::ForceFullBand,
        "bass_swap" => LowBandMode::ForceBassSwap,
        "simple_delay" => LowBandMode::ForceSimpleDelay,
        _ => LowBandMode::Auto,
    };
    let settings = CrossfadeSettings {
        enabled: ffi.enabled,
        duration_s: ffi.duration_s.clamp(MIN_CROSSFADE_S, MAX_CROSSFADE_S),
        curve_override,
        target_lufs: ffi.target_lufs,
        silence_trim_threshold_dbfs: ffi.silence_trim_dbfs,
        fast_skip_fade_ms: ffi
            .fast_skip_fade_ms
            .clamp(MIN_FAST_SKIP_MS, MAX_FAST_SKIP_MS),
    };
    let mut planner_cfg = PlannerConfig::default();
    planner_cfg.enable_beat_alignment = ffi.beat_align_enabled;
    planner_cfg.enable_tempo_ramp = ffi.tempo_ramp_enabled;
    planner_cfg.low_band = LowBandConfig {
        mode: low_mode,
        crossover_hz: ffi.crossover_hz,
        mono_below_crossover: ffi.mono_below_crossover,
        lfe_policy: LfePolicy::FollowLowBand,
        ..LowBandConfig::default()
    };
    (settings, planner_cfg)
}

fn build_telemetry(guard: &ControlState) -> FfiCrossfadeTelemetry {
    let snap = guard.publisher.telemetry();
    FfiCrossfadeTelemetry {
        state: match snap.state {
            TransitionState::Idle => "idle".to_string(),
            TransitionState::Armed => "armed".to_string(),
            TransitionState::Fading => "fading".to_string(),
            TransitionState::Completed => "completed".to_string(),
            TransitionState::Aborted => "aborted".to_string(),
        },
        active_plan_id: snap.active_plan_id,
        fade_progress_milli: snap.fade_progress_milli,
        incoming_underruns: snap.incoming_underruns,
        premature_outgoing_eofs: snap.premature_outgoing_eofs,
        non_finite_sanitized: snap.non_finite_sanitized,
        cached_hints_count: guard.hints_cache.len() as u32,
        spatial_output_mode: match guard.spatial_mode {
            SpatialOutputMode::PlatformNativeBed => "platform_native_bed".to_string(),
            SpatialOutputMode::SoftwareVirtualizer => "software_virtualizer".to_string(),
        },
        bus_channels: guard.bus_layout.channels() as u32,
        bus_sample_rate_hz: guard.bus_sample_rate_hz,
    }
}

fn skip_reason_label(reason: SkipReason) -> String {
    match reason {
        SkipReason::DisabledByUser => "disabled_by_user".to_string(),
        SkipReason::GaplessOrContinuousMix => "gapless_or_continuous_mix".to_string(),
        SkipReason::TrackTooShort => "track_too_short".to_string(),
        SkipReason::InvalidStreamParameters => "invalid_stream_parameters".to_string(),
    }
}

fn curve_label(curve: CurveLaw) -> String {
    match curve {
        CurveLaw::EqualPower => "equal_power".to_string(),
        CurveLaw::EqualGain => "equal_gain".to_string(),
        CurveLaw::Compromise45Db => "compromise_45db".to_string(),
    }
}

fn low_policy_label(policy: LowBandPolicy) -> String {
    match policy {
        LowBandPolicy::FullBand => "full_band".to_string(),
        LowBandPolicy::BassSwap { .. } => "bass_swap".to_string(),
        LowBandPolicy::SimpleDelay { .. } => "simple_delay".to_string(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn missing_hints_immediately_arms_default_equal_power_plan() {
        let ctrl = CrossfadeControlPlane::new();
        ctrl.update_settings(FfiCrossfadeSettings {
            enabled: true,
            duration_s: 6.0,
            ..FfiCrossfadeSettings::default()
        })
        .expect("valid settings");

        let summary = ctrl
            .plan_and_arm_transition(FfiTransitionPlanRequest {
                outgoing_content_id: "track_a_missing".to_string(),
                incoming_content_id: "track_b_missing".to_string(),
                out_total_frames: 48_000 * 180,
                in_total_frames: 48_000 * 200,
                sample_rate_hz: 48_000,
                out_channels: 2,
                in_channels: 2,
                is_continuous_mix: false,
            })
            .expect("default plan succeeds immediately");

        assert!(!summary.skip_crossfade);
        assert_eq!(summary.planned_by, "default");
        assert_eq!(summary.curve, "equal_power");
        assert_eq!(summary.len_frames, 48_000 * 6);
    }

    #[test]
    fn spatial_bus_config_selects_platform_native_bed_when_spatializer_active() {
        let ctrl = CrossfadeControlPlane::new();
        ctrl.configure_spatial_bus(FfiSpatialBusConfig {
            sample_rate_hz: 48_000,
            output_channels: 6,
            platform_spatializer_active: true,
        })
        .expect("valid 5.1 spatial bus");
        let t = ctrl.telemetry().expect("telemetry");
        assert_eq!(t.spatial_output_mode, "platform_native_bed");
        assert_eq!(t.bus_channels, 6);
    }
}
