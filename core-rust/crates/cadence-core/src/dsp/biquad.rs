use std::f32::consts::PI;
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicU32, Ordering};

use serde::{Deserialize, Serialize};

use crate::dsp::dither::AntiClickRamp;

pub const EQ_BAND_FREQS_HZ: [f32; 10] = [
    31.0, 62.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0,
];

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, uniffi::Enum)]
#[serde(rename_all = "snake_case")]
pub enum EqPreset {
    Flat,
    Acoustic,
    BassBoost,
    Classical,
    #[serde(alias = "electronic")]
    DanceElectronic,
    HipHop,
    Jazz,
    #[serde(alias = "vocal")]
    PodcastVoice,
    Pop,
    Rock,
    Custom,
}

impl EqPreset {
    pub fn preset_id(self) -> &'static str {
        match self {
            EqPreset::Flat => "flat",
            EqPreset::Acoustic => "acoustic",
            EqPreset::BassBoost => "bass_boost",
            EqPreset::Classical => "classical",
            EqPreset::DanceElectronic => "dance_electronic",
            EqPreset::HipHop => "hip_hop",
            EqPreset::Jazz => "jazz",
            EqPreset::PodcastVoice => "podcast_voice",
            EqPreset::Pop => "pop",
            EqPreset::Rock => "rock",
            EqPreset::Custom => "custom",
        }
    }

    pub fn default_gains_db(self) -> [f32; 10] {
        match self {
            EqPreset::Flat => [0.0; 10],
            EqPreset::Acoustic => [3.5, 3.0, 2.0, 0.5, 1.5, 2.0, 2.5, 3.0, 2.5, 1.5],
            EqPreset::BassBoost => [5.5, 4.5, 3.0, 1.5, 0.0, 0.0, 0.5, 1.0, 1.5, 1.5],
            EqPreset::Classical => [3.0, 2.5, 1.5, 0.5, -0.5, 0.0, 1.0, 2.5, 3.0, 3.5],
            EqPreset::DanceElectronic => [5.0, 4.0, 2.0, -1.0, -1.5, 1.5, 3.0, 4.0, 4.5, 4.0],
            EqPreset::HipHop => [6.0, 5.0, 2.5, 1.0, -0.5, 1.5, 2.5, 2.0, 3.0, 3.5],
            EqPreset::Jazz => [2.5, 2.0, 1.0, 1.5, -0.5, -0.5, 1.0, 2.0, 2.5, 3.0],
            EqPreset::PodcastVoice => [-4.0, -2.5, 0.5, 2.5, 3.5, 4.0, 3.0, 1.5, -1.0, -2.5],
            EqPreset::Pop => [-1.5, 0.5, 2.0, 3.0, 3.5, 2.5, 1.5, 1.0, 2.0, 2.5],
            EqPreset::Rock => [4.5, 3.5, 1.5, -1.0, -1.5, 1.0, 2.5, 3.5, 4.0, 4.5],
            EqPreset::Custom => [0.0; 10],
        }
    }

    pub fn default_preamp_db(self) -> f32 {
        match self {
            EqPreset::Flat => 0.0,
            EqPreset::Acoustic => -3.0,
            EqPreset::BassBoost => -5.0,
            EqPreset::Classical => -3.0,
            EqPreset::DanceElectronic => -4.5,
            EqPreset::HipHop => -5.0,
            EqPreset::Jazz => -2.5,
            EqPreset::PodcastVoice => -3.0,
            EqPreset::Pop => -3.0,
            EqPreset::Rock => -4.0,
            EqPreset::Custom => 0.0,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct RustDspConfig {
    pub eq_enabled: bool,
    pub preset: EqPreset,
    pub band_gains_db: Vec<f32>,
    pub bass_boost_db: f32,
    pub preamp_db: f32,
    pub loudness_normalization_enabled: bool,
    pub gapless_enabled: bool,
    pub crossfade_ms: u32,
    #[serde(default)]
    pub spatial_8d_enabled: bool,
    #[serde(default = "default_spatial_8d_intensity")]
    pub spatial_8d_intensity: f32,
    #[serde(default = "default_spatial_8d_speed_hz")]
    pub spatial_8d_speed_hz: f32,
    #[serde(default)]
    pub dj_mode_enabled: bool,
    #[serde(default = "default_dj_transition_ms")]
    pub dj_transition_ms: u32,
    #[serde(default = "default_true")]
    pub dj_bpm_aware_enabled: bool,
    #[serde(default)]
    pub effects_enabled: bool,
    #[serde(default = "default_true")]
    pub auto_headroom_enabled: bool,
    #[serde(default = "default_true")]
    pub limiter_enabled: bool,
    #[serde(default = "default_limiter_ceiling_db")]
    pub limiter_ceiling_db: f32,
    #[serde(default)]
    pub use_system_equalizer: bool,
    // --- B3 Spatial / Reverb / Delay / Stereo / Tier 2 Podcast Effects ---
    #[serde(default = "default_spatial_8d_period_sec")]
    pub spatial_8d_period_sec: f32,
    #[serde(default)]
    pub spatial_8d_direction_ccw: bool,
    #[serde(default = "default_stereo_width")]
    pub stereo_width: f32,
    #[serde(default)]
    pub balance: f32,
    #[serde(default)]
    pub reverb_mode: u8,
    #[serde(default = "default_reverb_mix")]
    pub reverb_mix: f32,
    #[serde(default = "default_reverb_room_size")]
    pub reverb_room_size: f32,
    #[serde(default = "default_reverb_damping")]
    pub reverb_damping: f32,
    #[serde(default)]
    pub delay_enabled: bool,
    #[serde(default = "default_delay_time_ms")]
    pub delay_time_ms: f32,
    #[serde(default = "default_delay_feedback")]
    pub delay_feedback: f32,
    #[serde(default = "default_delay_mix")]
    pub delay_mix: f32,
    #[serde(default = "default_true")]
    pub delay_ping_pong: bool,
    #[serde(default)]
    pub voice_clarity_enabled: bool,
    #[serde(default = "default_voice_clarity_amount")]
    pub voice_clarity_amount: f32,
    #[serde(default)]
    pub crossfeed_enabled: bool,
    #[serde(default = "default_crossfeed_amount")]
    pub crossfeed_amount: f32,
    #[serde(default)]
    pub loudness_enhancer_enabled: bool,
    #[serde(default = "default_loudness_enhancer_db")]
    pub loudness_enhancer_db: f32,
}

fn default_spatial_8d_intensity() -> f32 {
    cadence_dsp::DEFAULT_SPATIAL_8D_DEPTH
}

fn default_spatial_8d_speed_hz() -> f32 {
    1.0 / cadence_dsp::DEFAULT_SPATIAL_8D_PERIOD_SEC
}

fn default_spatial_8d_period_sec() -> f32 {
    cadence_dsp::DEFAULT_SPATIAL_8D_PERIOD_SEC
}

fn default_stereo_width() -> f32 {
    cadence_dsp::DEFAULT_STEREO_WIDTH
}

fn default_reverb_mix() -> f32 {
    cadence_dsp::DEFAULT_REVERB_MIX
}

fn default_reverb_room_size() -> f32 {
    cadence_dsp::DEFAULT_REVERB_ROOM_SIZE
}

fn default_reverb_damping() -> f32 {
    cadence_dsp::DEFAULT_REVERB_DAMPING
}

fn default_delay_time_ms() -> f32 {
    cadence_dsp::DEFAULT_DELAY_TIME_MS
}

fn default_delay_feedback() -> f32 {
    cadence_dsp::DEFAULT_DELAY_FEEDBACK
}

fn default_delay_mix() -> f32 {
    cadence_dsp::DEFAULT_DELAY_MIX
}

fn default_voice_clarity_amount() -> f32 {
    cadence_dsp::DEFAULT_VOICE_CLARITY_AMOUNT
}

fn default_crossfeed_amount() -> f32 {
    cadence_dsp::DEFAULT_CROSSFEED_AMOUNT
}

fn default_loudness_enhancer_db() -> f32 {
    cadence_dsp::DEFAULT_LOUDNESS_ENHANCER_DB
}

fn default_dj_transition_ms() -> u32 {
    6_000
}

fn default_true() -> bool {
    true
}

fn default_limiter_ceiling_db() -> f32 {
    -0.3
}

impl Default for RustDspConfig {
    fn default() -> Self {
        Self {
            eq_enabled: false,
            preset: EqPreset::Flat,
            band_gains_db: vec![0.0; 10],
            bass_boost_db: 0.0,
            preamp_db: 0.0,
            loudness_normalization_enabled: true,
            gapless_enabled: true,
            crossfade_ms: 0,
            spatial_8d_enabled: false,
            spatial_8d_intensity: cadence_dsp::DEFAULT_SPATIAL_8D_DEPTH,
            spatial_8d_speed_hz: 1.0 / cadence_dsp::DEFAULT_SPATIAL_8D_PERIOD_SEC,
            dj_mode_enabled: false,
            dj_transition_ms: 6_000,
            dj_bpm_aware_enabled: true,
            effects_enabled: false,
            auto_headroom_enabled: true,
            limiter_enabled: true,
            limiter_ceiling_db: -0.3,
            use_system_equalizer: false,
            spatial_8d_period_sec: cadence_dsp::DEFAULT_SPATIAL_8D_PERIOD_SEC,
            spatial_8d_direction_ccw: false,
            stereo_width: cadence_dsp::DEFAULT_STEREO_WIDTH,
            balance: cadence_dsp::DEFAULT_BALANCE,
            reverb_mode: 0,
            reverb_mix: cadence_dsp::DEFAULT_REVERB_MIX,
            reverb_room_size: cadence_dsp::DEFAULT_REVERB_ROOM_SIZE,
            reverb_damping: cadence_dsp::DEFAULT_REVERB_DAMPING,
            delay_enabled: false,
            delay_time_ms: cadence_dsp::DEFAULT_DELAY_TIME_MS,
            delay_feedback: cadence_dsp::DEFAULT_DELAY_FEEDBACK,
            delay_mix: cadence_dsp::DEFAULT_DELAY_MIX,
            delay_ping_pong: true,
            voice_clarity_enabled: false,
            voice_clarity_amount: cadence_dsp::DEFAULT_VOICE_CLARITY_AMOUNT,
            crossfeed_enabled: false,
            crossfeed_amount: cadence_dsp::DEFAULT_CROSSFEED_AMOUNT,
            loudness_enhancer_enabled: false,
            loudness_enhancer_db: cadence_dsp::DEFAULT_LOUDNESS_ENHANCER_DB,
        }
    }
}

impl RustDspConfig {
    /// True when any Cadence DSP processing stage (EQ, bass boost, preamp, 8D, reverb,
    /// delay, width, balance, Tier 2 effects, or replay gain) is actively modifying audio.
    pub fn has_active_dsp_processing(&self, track_replay_gain_db: f32) -> bool {
        if self.use_system_equalizer {
            return false;
        }
        let rg_active = self.loudness_normalization_enabled && track_replay_gain_db.abs() > 0.05;
        let width_or_balance =
            (self.stereo_width - 1.0).abs() > 0.01 || self.balance.abs() > 0.01;
        self.effects_enabled
            || self.eq_enabled
            || self.bass_boost_db.abs() > 0.05
            || self.preamp_db.abs() > 0.05
            || self.spatial_8d_enabled
            || self.reverb_mode != 0
            || self.delay_enabled
            || width_or_balance
            || self.voice_clarity_enabled
            || self.crossfeed_enabled
            || self.loudness_enhancer_enabled
            || rg_active
    }

    /// Converts control-plane config + per-track replay gain into a clamped `cadence_dsp` snapshot.
    pub fn to_cadence_dsp_snapshot(
        &self,
        track_replay_gain_db: f32,
        force_bypass: bool,
    ) -> cadence_dsp::DspParamsSnapshot {
        if force_bypass || self.use_system_equalizer {
            return cadence_dsp::DspParamsSnapshot {
                effects_enabled: false,
                ..cadence_dsp::DspParamsSnapshot::default()
            };
        }

        let rg_db = if self.loudness_normalization_enabled && track_replay_gain_db.is_finite() {
            track_replay_gain_db.clamp(-18.0, 12.0)
        } else {
            0.0
        };
        let combined_preamp_db = (self.preamp_db + rg_db).clamp(-18.0, 12.0);
        let master_enabled = self.has_active_dsp_processing(track_replay_gain_db);

        let bands = std::array::from_fn(|i| {
            let raw_gain = self.band_gains_db.get(i).copied().unwrap_or(0.0);
            cadence_dsp::EqBandParams::peaking(
                cadence_dsp::EQ_BAND_FREQS_HZ[i],
                cadence_dsp::DEFAULT_BAND_Q,
                raw_gain,
            )
        });

        let period_sec = if self.spatial_8d_period_sec.is_finite() && self.spatial_8d_period_sec > 0.0 {
            self.spatial_8d_period_sec
        } else if self.spatial_8d_speed_hz.is_finite() && self.spatial_8d_speed_hz > 1e-4 {
            1.0 / self.spatial_8d_speed_hz
        } else {
            cadence_dsp::DEFAULT_SPATIAL_8D_PERIOD_SEC
        };

        cadence_dsp::DspParamsSnapshot {
            effects_enabled: master_enabled,
            eq_enabled: self.eq_enabled,
            preamp_db: combined_preamp_db,
            auto_headroom_enabled: self.auto_headroom_enabled,
            limiter_enabled: self.limiter_enabled,
            limiter_ceiling_db: self.limiter_ceiling_db,
            limiter_release_ms: 60.0,
            crossfade_ms: cadence_dsp::DEFAULT_CROSSFADE_MS,
            bands,
            bass_boost_db: self.bass_boost_db,
            stereo_width: self.stereo_width,
            balance: self.balance,
            spatial_8d_enabled: self.spatial_8d_enabled,
            spatial_8d_period_sec: period_sec,
            spatial_8d_depth: self.spatial_8d_intensity,
            spatial_8d_direction: if self.spatial_8d_direction_ccw {
                cadence_dsp::Spatial8dDirection::CounterClockwise
            } else {
                cadence_dsp::Spatial8dDirection::Clockwise
            },
            reverb_mode: cadence_dsp::ReverbMode::from_u8(self.reverb_mode),
            reverb_mix: self.reverb_mix,
            reverb_room_size: self.reverb_room_size,
            reverb_damping: self.reverb_damping,
            delay_enabled: self.delay_enabled,
            delay_time_ms: self.delay_time_ms,
            delay_feedback: self.delay_feedback,
            delay_mix: self.delay_mix,
            delay_ping_pong: self.delay_ping_pong,
            voice_clarity_enabled: self.voice_clarity_enabled,
            voice_clarity_amount: self.voice_clarity_amount,
            crossfeed_enabled: self.crossfeed_enabled,
            crossfeed_amount: self.crossfeed_amount,
            loudness_enhancer_enabled: self.loudness_enhancer_enabled,
            loudness_enhancer_db: self.loudness_enhancer_db,
        }
        .clamped()
    }
}

/// Lock-free atomic DSP parameter store shared between control threads and audio processing.
/// Gains are stored in millibels (dB * 100) so atomic updates require zero Mutexes.
pub struct AtomicDspParams {
    pub eq_enabled: AtomicBool,
    pub loudness_norm_enabled: AtomicBool,
    pub gapless_enabled: AtomicBool,
    pub crossfade_ms: AtomicU32,
    pub preamp_mb: AtomicI32,
    pub bass_boost_mb: AtomicI32,
    pub replay_gain_mb: AtomicI32,
    pub band_gains_mb: [AtomicI32; 10],
    pub spatial_8d_enabled: AtomicBool,
    /// Intensity in milli-units (`0..=1000`).
    pub spatial_8d_intensity_milli: AtomicU32,
    /// Speed in milli-Hz (`50..=1000`).
    pub spatial_8d_speed_mhz: AtomicU32,
    pub dj_mode_enabled: AtomicBool,
    pub dj_transition_ms: AtomicU32,
    pub dj_bpm_aware_enabled: AtomicBool,
    pub generation: AtomicU32,
}

impl Default for AtomicDspParams {
    fn default() -> Self {
        Self {
            eq_enabled: AtomicBool::new(false),
            loudness_norm_enabled: AtomicBool::new(true),
            gapless_enabled: AtomicBool::new(true),
            crossfade_ms: AtomicU32::new(0),
            preamp_mb: AtomicI32::new(0),
            bass_boost_mb: AtomicI32::new(0),
            replay_gain_mb: AtomicI32::new(0),
            band_gains_mb: std::array::from_fn(|_| AtomicI32::new(0)),
            spatial_8d_enabled: AtomicBool::new(false),
            spatial_8d_intensity_milli: AtomicU32::new(550),
            spatial_8d_speed_mhz: AtomicU32::new(180),
            dj_mode_enabled: AtomicBool::new(false),
            dj_transition_ms: AtomicU32::new(6_000),
            dj_bpm_aware_enabled: AtomicBool::new(true),
            generation: AtomicU32::new(1),
        }
    }
}

impl AtomicDspParams {
    pub fn apply_config(&self, config: &RustDspConfig) {
        self.eq_enabled.store(config.eq_enabled, Ordering::Relaxed);
        self.loudness_norm_enabled
            .store(config.loudness_normalization_enabled, Ordering::Relaxed);
        self.gapless_enabled
            .store(config.gapless_enabled, Ordering::Relaxed);
        self.crossfade_ms
            .store(config.crossfade_ms.min(12_000), Ordering::Relaxed);
        self.preamp_mb
            .store((config.preamp_db.clamp(-12.0, 12.0) * 100.0).round() as i32, Ordering::Relaxed);
        self.bass_boost_mb.store(
            (config.bass_boost_db.clamp(0.0, 12.0) * 100.0).round() as i32,
            Ordering::Relaxed,
        );
        for (idx, slot) in self.band_gains_mb.iter().enumerate() {
            let db = config.band_gains_db.get(idx).copied().unwrap_or(0.0);
            slot.store((db.clamp(-12.0, 12.0) * 100.0).round() as i32, Ordering::Relaxed);
        }
        self.spatial_8d_enabled
            .store(config.spatial_8d_enabled, Ordering::Relaxed);
        self.spatial_8d_intensity_milli.store(
            (config.spatial_8d_intensity.clamp(0.0, 1.0) * 1000.0).round() as u32,
            Ordering::Relaxed,
        );
        self.spatial_8d_speed_mhz.store(
            (config.spatial_8d_speed_hz.clamp(0.05, 1.0) * 1000.0).round() as u32,
            Ordering::Relaxed,
        );
        self.dj_mode_enabled
            .store(config.dj_mode_enabled, Ordering::Relaxed);
        self.dj_transition_ms
            .store(config.dj_transition_ms.clamp(0, 12_000), Ordering::Relaxed);
        self.dj_bpm_aware_enabled
            .store(config.dj_bpm_aware_enabled, Ordering::Relaxed);
        self.generation.fetch_add(1, Ordering::Release);
    }

    pub fn set_track_replay_gain(&self, replay_gain_db: Option<f32>) {
        let mb = replay_gain_db
            .unwrap_or(0.0)
            .clamp(-18.0, 12.0)
            * 100.0;
        self.replay_gain_mb.store(mb.round() as i32, Ordering::Release);
        self.generation.fetch_add(1, Ordering::Release);
    }
}

#[derive(Debug, Clone, Copy)]
struct BiquadCoeffs {
    b0: f32,
    b1: f32,
    b2: f32,
    a1: f32,
    a2: f32,
}

impl BiquadCoeffs {
    fn unity() -> Self {
        Self {
            b0: 1.0,
            b1: 0.0,
            b2: 0.0,
            a1: 0.0,
            a2: 0.0,
        }
    }

    fn peaking_eq(sample_rate: f32, center_hz: f32, q: f32, gain_db: f32) -> Self {
        if gain_db.abs() < 0.05 || center_hz >= sample_rate * 0.48 {
            return Self::unity();
        }
        let a = 10.0f32.powf(gain_db / 40.0);
        let w0 = 2.0 * PI * center_hz / sample_rate;
        let cos_w0 = w0.cos();
        let alpha = w0.sin() / (2.0 * q);

        let b0 = 1.0 + alpha * a;
        let b1 = -2.0 * cos_w0;
        let b2 = 1.0 - alpha * a;
        let a0 = 1.0 + alpha / a;
        let a1 = -2.0 * cos_w0;
        let a2 = 1.0 - alpha / a;

        Self {
            b0: b0 / a0,
            b1: b1 / a0,
            b2: b2 / a0,
            a1: a1 / a0,
            a2: a2 / a0,
        }
    }

    fn low_shelf(sample_rate: f32, cutoff_hz: f32, gain_db: f32) -> Self {
        if gain_db.abs() < 0.05 {
            return Self::unity();
        }
        let a = 10.0f32.powf(gain_db / 40.0);
        let w0 = 2.0 * PI * cutoff_hz / sample_rate;
        let cos_w0 = w0.cos();
        let sin_w0 = w0.sin();
        let sqrt_a = a.sqrt();
        // Shelf slope S = 1.0
        let alpha = sin_w0 / 2.0 * ((a + 1.0 / a) * (1.0 / 1.0 - 1.0) + 2.0).sqrt();

        let b0 = a * ((a + 1.0) - (a - 1.0) * cos_w0 + 2.0 * sqrt_a * alpha);
        let b1 = 2.0 * a * ((a - 1.0) - (a + 1.0) * cos_w0);
        let b2 = a * ((a + 1.0) - (a - 1.0) * cos_w0 - 2.0 * sqrt_a * alpha);
        let a0 = (a + 1.0) + (a - 1.0) * cos_w0 + 2.0 * sqrt_a * alpha;
        let a1 = -2.0 * ((a - 1.0) + (a + 1.0) * cos_w0);
        let a2 = (a + 1.0) + (a - 1.0) * cos_w0 - 2.0 * sqrt_a * alpha;

        Self {
            b0: b0 / a0,
            b1: b1 / a0,
            b2: b2 / a0,
            a1: a1 / a0,
            a2: a2 / a0,
        }
    }
}

#[derive(Debug, Clone, Copy, Default)]
struct BiquadChannelState {
    z1: f32,
    z2: f32,
}

impl BiquadChannelState {
    #[inline]
    fn process_sample(&mut self, x: f32, c: &BiquadCoeffs) -> f32 {
        // Transposed Direct Form II for numerical stability
        let y = c.b0 * x + self.z1;
        self.z1 = c.b1 * x - c.a1 * y + self.z2;
        self.z2 = c.b2 * x - c.a2 * y;
        y
    }
}

#[derive(Debug, Clone)]
pub struct StereoBiquadEq {
    sample_rate_hz: f32,
    eq_enabled: bool,
    linear_gain: f32,
    bass_coeffs: BiquadCoeffs,
    bass_state: [BiquadChannelState; 2],
    band_coeffs: [BiquadCoeffs; 10],
    band_states: [[BiquadChannelState; 2]; 10],
    last_generation: u32,
    anti_click_ramp: AntiClickRamp,
}

impl StereoBiquadEq {
    pub fn new(sample_rate_hz: u32) -> Self {
        Self {
            sample_rate_hz: sample_rate_hz.max(8_000) as f32,
            eq_enabled: false,
            linear_gain: 1.0,
            bass_coeffs: BiquadCoeffs::unity(),
            bass_state: [BiquadChannelState::default(); 2],
            band_coeffs: [BiquadCoeffs::unity(); 10],
            band_states: [[BiquadChannelState::default(); 2]; 10],
            last_generation: 0,
            anti_click_ramp: AntiClickRamp::default(),
        }
    }

    pub fn trigger_anti_click_fade(&mut self, duration_ms: u32) {
        self.anti_click_ramp
            .trigger_fade_in(self.sample_rate_hz as u32, duration_ms);
    }

    pub fn set_sample_rate(&mut self, sample_rate_hz: u32) {
        let rate = sample_rate_hz.max(8_000) as f32;
        if (self.sample_rate_hz - rate).abs() > 1.0 {
            self.sample_rate_hz = rate;
            self.last_generation = 0; // force coeff rebuild
            self.reset_state();
        }
    }

    pub fn reset_state(&mut self) {
        self.bass_state = [BiquadChannelState::default(); 2];
        self.band_states = [[BiquadChannelState::default(); 2]; 10];
    }

    pub fn sync_from_atomics(&mut self, params: &AtomicDspParams) {
        let gen = params.generation.load(Ordering::Acquire);
        if gen == self.last_generation {
            return;
        }
        self.last_generation = gen;
        self.eq_enabled = params.eq_enabled.load(Ordering::Relaxed);

        let preamp_db = params.preamp_mb.load(Ordering::Relaxed) as f32 / 100.0;
        let rg_db = if params.loudness_norm_enabled.load(Ordering::Relaxed) {
            params.replay_gain_mb.load(Ordering::Relaxed) as f32 / 100.0
        } else {
            0.0
        };
        let total_db = (preamp_db + rg_db).clamp(-24.0, 12.0);
        let next_gain = 10.0f32.powf(total_db / 20.0);
        if (next_gain - self.linear_gain).abs() > 0.01 {
            self.anti_click_ramp
                .trigger_gain_step(1.0, self.sample_rate_hz as u32, 8);
        }
        self.linear_gain = next_gain;

        let bass_db = if self.eq_enabled {
            params.bass_boost_mb.load(Ordering::Relaxed) as f32 / 100.0
        } else {
            0.0
        };
        self.bass_coeffs = BiquadCoeffs::low_shelf(self.sample_rate_hz, 85.0, bass_db);

        for i in 0..10 {
            let gain_db = if self.eq_enabled {
                params.band_gains_mb[i].load(Ordering::Relaxed) as f32 / 100.0
            } else {
                0.0
            };
            self.band_coeffs[i] =
                BiquadCoeffs::peaking_eq(self.sample_rate_hz, EQ_BAND_FREQS_HZ[i], 1.41, gain_db);
        }
    }

    /// Processes interleaved stereo samples in-place with zero heap allocations.
    pub fn process_interleaved(&mut self, samples: &mut [f32]) {
        let apply_filters = self.eq_enabled;
        let gain = self.linear_gain;
        let unity_gain = (gain - 1.0).abs() < 0.001;
        let ramping = self.anti_click_ramp.is_ramping();

        if !apply_filters && unity_gain && !ramping {
            return;
        }

        for frame in samples.chunks_exact_mut(2) {
            let ramp = self.anti_click_ramp.next_gain();
            let mut l = frame[0] * gain * ramp;
            let mut r = frame[1] * gain * ramp;

            if apply_filters {
                l = self.bass_state[0].process_sample(l, &self.bass_coeffs);
                r = self.bass_state[1].process_sample(r, &self.bass_coeffs);

                for band in 0..10 {
                    l = self.band_states[band][0].process_sample(l, &self.band_coeffs[band]);
                    r = self.band_states[band][1].process_sample(r, &self.band_coeffs[band]);
                }
            }

            frame[0] = soft_limit(l);
            frame[1] = soft_limit(r);
        }
    }
}

#[inline]
pub(crate) fn soft_limit(sample: f32) -> f32 {
    if !sample.is_finite() {
        return 0.0;
    }
    if sample > 0.95 {
        0.95 + 0.05 * ((sample - 0.95) / 0.05).tanh()
    } else if sample < -0.95 {
        -0.95 - 0.05 * ((-sample - 0.95) / 0.05).tanh()
    } else {
        sample
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn biquad_eq_applies_boost_and_keeps_samples_finite() {
        let params = AtomicDspParams::default();
        params.apply_config(&RustDspConfig {
            eq_enabled: true,
            preset: EqPreset::BassBoost,
            band_gains_db: EqPreset::BassBoost.default_gains_db().to_vec(),
            bass_boost_db: 6.0,
            preamp_db: 3.0,
            loudness_normalization_enabled: false,
            gapless_enabled: true,
            crossfade_ms: 0,
            ..Default::default()
        });

        let mut eq = StereoBiquadEq::new(48_000);
        eq.sync_from_atomics(&params);

        // Generate 60 Hz stereo sine wave
        let frames = 2048;
        let mut samples = Vec::with_capacity(frames * 2);
        for i in 0..frames {
            let v = (2.0 * PI * 60.0 * i as f32 / 48_000.0).sin() * 0.2;
            samples.push(v);
            samples.push(v);
        }
        let rms_before: f32 =
            (samples.iter().map(|s| s * s).sum::<f32>() / samples.len() as f32).sqrt();

        eq.process_interleaved(&mut samples);

        let rms_after: f32 =
            (samples.iter().map(|s| s * s).sum::<f32>() / samples.len() as f32).sqrt();
        assert!(samples.iter().all(|s| s.is_finite() && s.abs() <= 1.0));
        assert!(rms_after > rms_before * 1.5, "60Hz energy should be boosted");
    }

    #[test]
    fn presets_have_unique_ids_ten_valid_bands_and_safe_preamps() {
        let all_presets = [
            EqPreset::Flat,
            EqPreset::Acoustic,
            EqPreset::BassBoost,
            EqPreset::Classical,
            EqPreset::DanceElectronic,
            EqPreset::HipHop,
            EqPreset::Jazz,
            EqPreset::PodcastVoice,
            EqPreset::Pop,
            EqPreset::Rock,
            EqPreset::Custom,
        ];

        let mut seen_ids = std::collections::HashSet::new();
        for preset in all_presets {
            let id = preset.preset_id();
            assert!(seen_ids.insert(id), "Duplicate preset ID: {}", id);

            let gains = preset.default_gains_db();
            assert_eq!(gains.len(), 10, "Preset {} must have 10 bands", id);
            for g in gains {
                assert!(g >= -12.0 && g <= 12.0, "Gain {} out of range for {}", g, id);
            }

            let preamp = preset.default_preamp_db();
            assert!(
                preamp <= 0.0 && preamp >= -12.0,
                "Preamp {} out of range for {}",
                preamp,
                id
            );
        }

        // Flat must be strictly neutral
        assert_eq!(EqPreset::Flat.default_gains_db(), [0.0; 10]);
        assert_eq!(EqPreset::Flat.default_preamp_db(), 0.0);
    }

    #[test]
    fn preset_serde_supports_standard_and_alias_names() {
        let de_dance: EqPreset = serde_json::from_str("\"dance_electronic\"").unwrap();
        assert_eq!(de_dance, EqPreset::DanceElectronic);

        let de_alias: EqPreset = serde_json::from_str("\"electronic\"").unwrap();
        assert_eq!(de_alias, EqPreset::DanceElectronic);

        let de_podcast: EqPreset = serde_json::from_str("\"podcast_voice\"").unwrap();
        assert_eq!(de_podcast, EqPreset::PodcastVoice);

        let de_vocal: EqPreset = serde_json::from_str("\"vocal\"").unwrap();
        assert_eq!(de_vocal, EqPreset::PodcastVoice);
    }
}
