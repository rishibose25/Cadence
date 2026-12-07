//! Lock-free atomic DSP parameter snapshots, 10-band EQ parameters, B3 spatial/reverb/delay/
//! podcast effect parameters, and exact frequency-grid auto-headroom calculation.

use std::sync::atomic::{fence, AtomicBool, AtomicU32, AtomicU64, AtomicU8, Ordering};
use std::sync::Mutex;

use serde::{Deserialize, Serialize};

use crate::biquad::{BiquadCoeffs, EqFilterKind, DEFAULT_BAND_Q, EQ_BAND_FREQS_HZ};
use crate::delay::{
    DEFAULT_DELAY_FEEDBACK, DEFAULT_DELAY_MIX, DEFAULT_DELAY_TIME_MS, MAX_DELAY_FEEDBACK,
    MAX_DELAY_MIX, MAX_DELAY_TIME_MS, MIN_DELAY_TIME_MS,
};
use crate::effects::{
    DEFAULT_BALANCE, DEFAULT_CROSSFEED_AMOUNT, DEFAULT_LOUDNESS_ENHANCER_DB, DEFAULT_STEREO_WIDTH,
    DEFAULT_VOICE_CLARITY_AMOUNT, MAX_BALANCE, MAX_LOUDNESS_ENHANCER_DB, MAX_STEREO_WIDTH,
    MIN_BALANCE, MIN_STEREO_WIDTH,
};
use crate::reverb::{
    ReverbMode, DEFAULT_REVERB_DAMPING, DEFAULT_REVERB_MIX, DEFAULT_REVERB_ROOM_SIZE,
    MAX_REVERB_MIX,
};
use crate::spatial8d::{
    Spatial8dDirection, DEFAULT_SPATIAL_8D_DEPTH, DEFAULT_SPATIAL_8D_PERIOD_SEC,
    MAX_SPATIAL_8D_PERIOD_SEC, MIN_SPATIAL_8D_PERIOD_SEC,
};

pub const EQ_BAND_COUNT: usize = 10;
pub const MIN_BAND_GAIN_DB: f32 = -15.0;
pub const MAX_BAND_GAIN_DB: f32 = 15.0;
pub const MAX_BASS_BOOST_DB: f32 = 12.0;
pub const MIN_PREAMP_DB: f32 = -18.0;
pub const MAX_PREAMP_DB: f32 = 12.0;
pub const MIN_LIMITER_CEILING_DB: f32 = -6.0;
pub const MAX_LIMITER_CEILING_DB: f32 = -0.05;
pub const MIN_CROSSFADE_MS: f32 = 5.0;
pub const MAX_CROSSFADE_MS: f32 = 20.0;
pub const DEFAULT_CROSSFADE_MS: f32 = 12.0;
pub const MAX_AUTO_HEADROOM_REDUCTION_DB: f64 = 18.0;

#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub struct EqBandParams {
    pub enabled: bool,
    pub kind: EqFilterKind,
    pub freq_hz: f32,
    pub q: f32,
    pub gain_db: f32,
}

impl EqBandParams {
    pub const fn peaking(freq_hz: f32, q: f32, gain_db: f32) -> Self {
        Self {
            enabled: true,
            kind: EqFilterKind::Peaking,
            freq_hz,
            q,
            gain_db,
        }
    }

    pub fn clamped(self) -> Self {
        let freq = if self.freq_hz.is_finite() {
            self.freq_hz.clamp(20.0, 22_000.0)
        } else {
            1_000.0
        };
        let q = if self.q.is_finite() {
            self.q.clamp(0.1, 18.0)
        } else {
            DEFAULT_BAND_Q
        };
        let gain = if self.gain_db.is_finite() {
            self.gain_db.clamp(MIN_BAND_GAIN_DB, MAX_BAND_GAIN_DB)
        } else {
            0.0
        };
        Self {
            enabled: self.enabled,
            kind: self.kind,
            freq_hz: freq,
            q,
            gain_db: gain,
        }
    }
}

fn default_stereo_width() -> f32 {
    DEFAULT_STEREO_WIDTH
}
fn default_spatial_8d_period() -> f32 {
    DEFAULT_SPATIAL_8D_PERIOD_SEC
}
fn default_spatial_8d_depth() -> f32 {
    DEFAULT_SPATIAL_8D_DEPTH
}
fn default_reverb_mix() -> f32 {
    DEFAULT_REVERB_MIX
}
fn default_reverb_room_size() -> f32 {
    DEFAULT_REVERB_ROOM_SIZE
}
fn default_reverb_damping() -> f32 {
    DEFAULT_REVERB_DAMPING
}
fn default_delay_time_ms() -> f32 {
    DEFAULT_DELAY_TIME_MS
}
fn default_delay_feedback() -> f32 {
    DEFAULT_DELAY_FEEDBACK
}
fn default_delay_mix() -> f32 {
    DEFAULT_DELAY_MIX
}
fn default_delay_ping_pong() -> bool {
    true
}
fn default_voice_clarity_amount() -> f32 {
    DEFAULT_VOICE_CLARITY_AMOUNT
}
fn default_crossfeed_amount() -> f32 {
    DEFAULT_CROSSFEED_AMOUNT
}
fn default_loudness_enhancer_db() -> f32 {
    DEFAULT_LOUDNESS_ENHANCER_DB
}

/// Complete, self-contained immutable parameter snapshot for a DSP pipeline instance.
#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub struct DspParamsSnapshot {
    /// Master effects toggle. When `false`, pipeline smoothly crossfades to bit-exact bypass.
    pub effects_enabled: bool,
    /// Enables the 10-band EQ stage when `effects_enabled` is true.
    pub eq_enabled: bool,
    /// Manual preamp gain in dB (`-18.0..=+12.0`).
    pub preamp_db: f32,
    /// Automatically attenuates headroom by the peak summed positive EQ + bass boost to prevent clipping.
    pub auto_headroom_enabled: bool,
    /// Enables the brickwall peak limiter stage when `effects_enabled` is true.
    pub limiter_enabled: bool,
    /// Limiter ceiling in dBFS (`-6.0..=-0.05`, default `-0.3`).
    pub limiter_ceiling_db: f32,
    /// Limiter release time in milliseconds (`10.0..=500.0`, default `60.0`).
    pub limiter_release_ms: f32,
    /// Crossfade & coefficient smoothing duration in milliseconds (`5.0..=20.0`, default `12.0`).
    pub crossfade_ms: f32,
    /// 10 parametric/graphic EQ bands.
    pub bands: [EqBandParams; EQ_BAND_COUNT],

    // --- B3 Tier 1 & Tier 2 Effects ---
    /// Dedicated low-shelf bass boost (`0.0..=12.0 dB` at 85 Hz).
    #[serde(default)]
    pub bass_boost_db: f32,
    /// Stereo M/S width (`0.0` mono .. `1.0` unity .. `2.0` wide) with 120 Hz bass-mono guard.
    #[serde(default = "default_stereo_width")]
    pub stereo_width: f32,
    /// L/R pan balance (`-1.0` full left .. `0.0` center .. `+1.0` full right).
    #[serde(default)]
    pub balance: f32,

    /// 8D spatial movement (headphones recommended).
    #[serde(default)]
    pub spatial_8d_enabled: bool,
    #[serde(default = "default_spatial_8d_period")]
    pub spatial_8d_period_sec: f32,
    #[serde(default = "default_spatial_8d_depth")]
    pub spatial_8d_depth: f32,
    #[serde(default)]
    pub spatial_8d_direction: Spatial8dDirection,

    /// Room / Hall algorithmic stereo reverb.
    #[serde(default)]
    pub reverb_mode: ReverbMode,
    #[serde(default = "default_reverb_mix")]
    pub reverb_mix: f32,
    #[serde(default = "default_reverb_room_size")]
    pub reverb_room_size: f32,
    #[serde(default = "default_reverb_damping")]
    pub reverb_damping: f32,

    /// Stereo / ping-pong damped delay.
    #[serde(default)]
    pub delay_enabled: bool,
    #[serde(default = "default_delay_time_ms")]
    pub delay_time_ms: f32,
    #[serde(default = "default_delay_feedback")]
    pub delay_feedback: f32,
    #[serde(default = "default_delay_mix")]
    pub delay_mix: f32,
    #[serde(default = "default_delay_ping_pong")]
    pub delay_ping_pong: bool,

    /// Tier 2: Podcast Voice Clarity (85 Hz HPF + de-mud + 3 kHz presence + upward speech leveling).
    #[serde(default)]
    pub voice_clarity_enabled: bool,
    #[serde(default = "default_voice_clarity_amount")]
    pub voice_clarity_amount: f32,

    /// Tier 2: Bauer/Linkwitz headphone crossfeed (~700 Hz LPF + ~0.26 ms contralateral bleed).
    #[serde(default)]
    pub crossfeed_enabled: bool,
    #[serde(default = "default_crossfeed_amount")]
    pub crossfeed_amount: f32,

    /// Tier 2: Loudness Enhancer (program-dependent boost + soft knee into final PeakLimiter).
    #[serde(default)]
    pub loudness_enhancer_enabled: bool,
    #[serde(default = "default_loudness_enhancer_db")]
    pub loudness_enhancer_db: f32,
}

impl Default for DspParamsSnapshot {
    fn default() -> Self {
        let bands = std::array::from_fn(|idx| {
            EqBandParams::peaking(EQ_BAND_FREQS_HZ[idx], DEFAULT_BAND_Q, 0.0)
        });
        Self {
            effects_enabled: false,
            eq_enabled: false,
            preamp_db: 0.0,
            auto_headroom_enabled: true,
            limiter_enabled: true,
            limiter_ceiling_db: -0.3,
            limiter_release_ms: 60.0,
            crossfade_ms: DEFAULT_CROSSFADE_MS,
            bands,
            bass_boost_db: 0.0,
            stereo_width: DEFAULT_STEREO_WIDTH,
            balance: DEFAULT_BALANCE,
            spatial_8d_enabled: false,
            spatial_8d_period_sec: DEFAULT_SPATIAL_8D_PERIOD_SEC,
            spatial_8d_depth: DEFAULT_SPATIAL_8D_DEPTH,
            spatial_8d_direction: Spatial8dDirection::Clockwise,
            reverb_mode: ReverbMode::Off,
            reverb_mix: DEFAULT_REVERB_MIX,
            reverb_room_size: DEFAULT_REVERB_ROOM_SIZE,
            reverb_damping: DEFAULT_REVERB_DAMPING,
            delay_enabled: false,
            delay_time_ms: DEFAULT_DELAY_TIME_MS,
            delay_feedback: DEFAULT_DELAY_FEEDBACK,
            delay_mix: DEFAULT_DELAY_MIX,
            delay_ping_pong: true,
            voice_clarity_enabled: false,
            voice_clarity_amount: DEFAULT_VOICE_CLARITY_AMOUNT,
            crossfeed_enabled: false,
            crossfeed_amount: DEFAULT_CROSSFEED_AMOUNT,
            loudness_enhancer_enabled: false,
            loudness_enhancer_db: DEFAULT_LOUDNESS_ENHANCER_DB,
        }
    }
}

#[inline]
fn clamp_finite(value: f32, min: f32, max: f32, fallback: f32) -> f32 {
    if value.is_finite() {
        value.clamp(min, max)
    } else {
        fallback
    }
}

impl DspParamsSnapshot {
    pub fn clamped(self) -> Self {
        let mut bands = self.bands;
        for band in &mut bands {
            *band = band.clamped();
        }
        Self {
            effects_enabled: self.effects_enabled,
            eq_enabled: self.eq_enabled,
            preamp_db: clamp_finite(self.preamp_db, MIN_PREAMP_DB, MAX_PREAMP_DB, 0.0),
            auto_headroom_enabled: self.auto_headroom_enabled,
            limiter_enabled: self.limiter_enabled,
            limiter_ceiling_db: clamp_finite(
                self.limiter_ceiling_db,
                MIN_LIMITER_CEILING_DB,
                MAX_LIMITER_CEILING_DB,
                -0.3,
            ),
            limiter_release_ms: clamp_finite(self.limiter_release_ms, 10.0, 500.0, 60.0),
            crossfade_ms: clamp_finite(
                self.crossfade_ms,
                MIN_CROSSFADE_MS,
                MAX_CROSSFADE_MS,
                DEFAULT_CROSSFADE_MS,
            ),
            bands,
            bass_boost_db: clamp_finite(self.bass_boost_db, 0.0, MAX_BASS_BOOST_DB, 0.0),
            stereo_width: clamp_finite(
                self.stereo_width,
                MIN_STEREO_WIDTH,
                MAX_STEREO_WIDTH,
                DEFAULT_STEREO_WIDTH,
            ),
            balance: clamp_finite(self.balance, MIN_BALANCE, MAX_BALANCE, DEFAULT_BALANCE),
            spatial_8d_enabled: self.spatial_8d_enabled,
            spatial_8d_period_sec: clamp_finite(
                self.spatial_8d_period_sec,
                MIN_SPATIAL_8D_PERIOD_SEC,
                MAX_SPATIAL_8D_PERIOD_SEC,
                DEFAULT_SPATIAL_8D_PERIOD_SEC,
            ),
            spatial_8d_depth: clamp_finite(
                self.spatial_8d_depth,
                0.0,
                1.0,
                DEFAULT_SPATIAL_8D_DEPTH,
            ),
            spatial_8d_direction: self.spatial_8d_direction,
            reverb_mode: self.reverb_mode,
            reverb_mix: clamp_finite(self.reverb_mix, 0.0, MAX_REVERB_MIX, DEFAULT_REVERB_MIX),
            reverb_room_size: clamp_finite(
                self.reverb_room_size,
                0.15,
                0.92,
                DEFAULT_REVERB_ROOM_SIZE,
            ),
            reverb_damping: clamp_finite(self.reverb_damping, 0.05, 0.90, DEFAULT_REVERB_DAMPING),
            delay_enabled: self.delay_enabled,
            delay_time_ms: clamp_finite(
                self.delay_time_ms,
                MIN_DELAY_TIME_MS,
                MAX_DELAY_TIME_MS,
                DEFAULT_DELAY_TIME_MS,
            ),
            delay_feedback: clamp_finite(
                self.delay_feedback,
                0.0,
                MAX_DELAY_FEEDBACK,
                DEFAULT_DELAY_FEEDBACK,
            ),
            delay_mix: clamp_finite(self.delay_mix, 0.0, MAX_DELAY_MIX, DEFAULT_DELAY_MIX),
            delay_ping_pong: self.delay_ping_pong,
            voice_clarity_enabled: self.voice_clarity_enabled,
            voice_clarity_amount: clamp_finite(
                self.voice_clarity_amount,
                0.0,
                1.0,
                DEFAULT_VOICE_CLARITY_AMOUNT,
            ),
            crossfeed_enabled: self.crossfeed_enabled,
            crossfeed_amount: clamp_finite(
                self.crossfeed_amount,
                0.0,
                1.0,
                DEFAULT_CROSSFEED_AMOUNT,
            ),
            loudness_enhancer_enabled: self.loudness_enhancer_enabled,
            loudness_enhancer_db: clamp_finite(
                self.loudness_enhancer_db,
                0.0,
                MAX_LOUDNESS_ENHANCER_DB,
                DEFAULT_LOUDNESS_ENHANCER_DB,
            ),
        }
    }

    /// Computes exact per-band biquad coefficients for `sample_rate_hz` with zero allocations.
    pub fn design_eq_coeffs(&self, sample_rate_hz: f64) -> [BiquadCoeffs; EQ_BAND_COUNT] {
        let mut out = [BiquadCoeffs::unity(); EQ_BAND_COUNT];
        if !self.eq_enabled {
            return out;
        }
        for (idx, band) in self.bands.iter().enumerate() {
            if band.enabled && band.gain_db.abs() >= 1e-4 {
                out[idx] = BiquadCoeffs::design(
                    band.kind,
                    sample_rate_hz,
                    f64::from(band.freq_hz),
                    f64::from(band.q),
                    f64::from(band.gain_db),
                );
            }
        }
        out
    }

    /// Computes the dedicated 85 Hz low-shelf bass-boost biquad with zero allocations.
    pub fn design_bass_boost_coeff(&self, sample_rate_hz: f64) -> BiquadCoeffs {
        if self.bass_boost_db > 0.05 {
            BiquadCoeffs::design(
                EqFilterKind::LowShelf,
                sample_rate_hz,
                85.0,
                0.707,
                f64::from(self.bass_boost_db.clamp(0.0, MAX_BASS_BOOST_DB)),
            )
        } else {
            BiquadCoeffs::unity()
        }
    }

    /// Evaluates the exact cascaded EQ + bass-boost peak positive boost in dB across a log-spaced
    /// audible grid plus every enabled band center, returning the recommended non-positive
    /// auto-headroom gain offset in dB (`-18.0..=0.0`). Zero heap allocations.
    pub fn compute_auto_headroom_db(
        &self,
        coeffs: &[BiquadCoeffs; EQ_BAND_COUNT],
        sample_rate_hz: f64,
    ) -> f64 {
        let bass_coeff = self.design_bass_boost_coeff(sample_rate_hz);
        let has_bass = !bass_coeff.is_unity();
        if !self.auto_headroom_enabled || (!self.eq_enabled && !has_bass) || sample_rate_hz < 8_000.0
        {
            return 0.0;
        }

        let nyquist_guard = (sample_rate_hz * 0.45).min(20_000.0);
        if nyquist_guard <= 20.0 {
            return 0.0;
        }

        let mut max_boost_db = 0.0_f64;

        // 1) Check exact center frequency of every active band (plus 85 Hz bass shelf).
        for band in &self.bands {
            if band.enabled {
                let f = f64::from(band.freq_hz).clamp(20.0, nyquist_guard);
                let db = cascade_magnitude_with_bass_db(coeffs, &bass_coeff, f, sample_rate_hz);
                if db > max_boost_db {
                    max_boost_db = db;
                }
            }
        }
        if has_bass {
            let db = cascade_magnitude_with_bass_db(coeffs, &bass_coeff, 60.0, sample_rate_hz);
            if db > max_boost_db {
                max_boost_db = db;
            }
        }

        // 2) Check 64 log-spaced points across [20 Hz, nyquist_guard] to catch overlapping band sums.
        const GRID_POINTS: usize = 64;
        let ratio = (nyquist_guard / 20.0).ln();
        for i in 0..GRID_POINTS {
            let t = i as f64 / (GRID_POINTS - 1) as f64;
            let freq = 20.0 * (t * ratio).exp();
            let db = cascade_magnitude_with_bass_db(coeffs, &bass_coeff, freq, sample_rate_hz);
            if db > max_boost_db {
                max_boost_db = db;
            }
        }

        if max_boost_db <= 0.0 {
            0.0
        } else {
            (-max_boost_db).clamp(-MAX_AUTO_HEADROOM_REDUCTION_DB, 0.0)
        }
    }
}

/// Evaluates the exact cascaded magnitude response (dB) of all 10 EQ biquads at `freq_hz`.
pub fn cascade_magnitude_db(
    coeffs: &[BiquadCoeffs; EQ_BAND_COUNT],
    freq_hz: f64,
    sample_rate_hz: f64,
) -> f64 {
    let mut total_mag = 1.0_f64;
    for c in coeffs {
        if !c.is_unity() {
            total_mag *= c.magnitude_at(freq_hz, sample_rate_hz);
        }
    }
    20.0 * total_mag.max(1e-12).log10()
}

fn cascade_magnitude_with_bass_db(
    coeffs: &[BiquadCoeffs; EQ_BAND_COUNT],
    bass_coeff: &BiquadCoeffs,
    freq_hz: f64,
    sample_rate_hz: f64,
) -> f64 {
    let mut total_mag = 1.0_f64;
    for c in coeffs {
        if !c.is_unity() {
            total_mag *= c.magnitude_at(freq_hz, sample_rate_hz);
        }
    }
    if !bass_coeff.is_unity() {
        total_mag *= bass_coeff.magnitude_at(freq_hz, sample_rate_hz);
    }
    20.0 * total_mag.max(1e-12).log10()
}

#[derive(Debug)]
struct AtomicEqBand {
    enabled: AtomicBool,
    kind: AtomicU8,
    freq_bits: AtomicU32,
    q_bits: AtomicU32,
    gain_bits: AtomicU32,
}

impl AtomicEqBand {
    fn new(band: EqBandParams) -> Self {
        Self {
            enabled: AtomicBool::new(band.enabled),
            kind: AtomicU8::new(band.kind as u8),
            freq_bits: AtomicU32::new(band.freq_hz.to_bits()),
            q_bits: AtomicU32::new(band.q.to_bits()),
            gain_bits: AtomicU32::new(band.gain_db.to_bits()),
        }
    }

    #[inline]
    fn store(&self, band: EqBandParams) {
        self.enabled.store(band.enabled, Ordering::Relaxed);
        self.kind.store(band.kind as u8, Ordering::Relaxed);
        self.freq_bits
            .store(band.freq_hz.to_bits(), Ordering::Relaxed);
        self.q_bits.store(band.q.to_bits(), Ordering::Relaxed);
        self.gain_bits
            .store(band.gain_db.to_bits(), Ordering::Relaxed);
    }

    #[inline]
    fn load(&self) -> EqBandParams {
        EqBandParams {
            enabled: self.enabled.load(Ordering::Relaxed),
            kind: EqFilterKind::from_u8(self.kind.load(Ordering::Relaxed)),
            freq_hz: f32::from_bits(self.freq_bits.load(Ordering::Relaxed)),
            q: f32::from_bits(self.q_bits.load(Ordering::Relaxed)),
            gain_db: f32::from_bits(self.gain_bits.load(Ordering::Relaxed)),
        }
    }
}

/// Wait-free (on the audio thread) atomic parameter bridge between control threads and
/// real-time audio callbacks. Uses a safe-Rust sequence-counter protocol (`seq_begin` /
/// `seq_end`) so audio-thread reads are strictly lock-free, allocation-free, and tear-free.
pub struct AtomicDspParamBridge {
    /// Serializes concurrent control-thread writers ONLY; NEVER touched by the audio thread.
    control_writer_lock: Mutex<()>,
    seq_begin: AtomicU64,
    seq_end: AtomicU64,
    effects_enabled: AtomicBool,
    eq_enabled: AtomicBool,
    preamp_bits: AtomicU32,
    auto_headroom_enabled: AtomicBool,
    limiter_enabled: AtomicBool,
    limiter_ceiling_bits: AtomicU32,
    limiter_release_bits: AtomicU32,
    crossfade_ms_bits: AtomicU32,
    bands: [AtomicEqBand; EQ_BAND_COUNT],
    // B3 effect atomics
    bass_boost_bits: AtomicU32,
    stereo_width_bits: AtomicU32,
    balance_bits: AtomicU32,
    spatial_8d_enabled: AtomicBool,
    spatial_8d_period_bits: AtomicU32,
    spatial_8d_depth_bits: AtomicU32,
    spatial_8d_direction: AtomicU8,
    reverb_mode: AtomicU8,
    reverb_mix_bits: AtomicU32,
    reverb_room_size_bits: AtomicU32,
    reverb_damping_bits: AtomicU32,
    delay_enabled: AtomicBool,
    delay_time_ms_bits: AtomicU32,
    delay_feedback_bits: AtomicU32,
    delay_mix_bits: AtomicU32,
    delay_ping_pong: AtomicBool,
    voice_clarity_enabled: AtomicBool,
    voice_clarity_amount_bits: AtomicU32,
    crossfeed_enabled: AtomicBool,
    crossfeed_amount_bits: AtomicU32,
    loudness_enhancer_enabled: AtomicBool,
    loudness_enhancer_db_bits: AtomicU32,
}

impl Default for AtomicDspParamBridge {
    fn default() -> Self {
        Self::new(DspParamsSnapshot::default())
    }
}

impl AtomicDspParamBridge {
    pub fn new(initial: DspParamsSnapshot) -> Self {
        let clean = initial.clamped();
        Self {
            control_writer_lock: Mutex::new(()),
            seq_begin: AtomicU64::new(1),
            seq_end: AtomicU64::new(1),
            effects_enabled: AtomicBool::new(clean.effects_enabled),
            eq_enabled: AtomicBool::new(clean.eq_enabled),
            preamp_bits: AtomicU32::new(clean.preamp_db.to_bits()),
            auto_headroom_enabled: AtomicBool::new(clean.auto_headroom_enabled),
            limiter_enabled: AtomicBool::new(clean.limiter_enabled),
            limiter_ceiling_bits: AtomicU32::new(clean.limiter_ceiling_db.to_bits()),
            limiter_release_bits: AtomicU32::new(clean.limiter_release_ms.to_bits()),
            crossfade_ms_bits: AtomicU32::new(clean.crossfade_ms.to_bits()),
            bands: std::array::from_fn(|i| AtomicEqBand::new(clean.bands[i])),
            bass_boost_bits: AtomicU32::new(clean.bass_boost_db.to_bits()),
            stereo_width_bits: AtomicU32::new(clean.stereo_width.to_bits()),
            balance_bits: AtomicU32::new(clean.balance.to_bits()),
            spatial_8d_enabled: AtomicBool::new(clean.spatial_8d_enabled),
            spatial_8d_period_bits: AtomicU32::new(clean.spatial_8d_period_sec.to_bits()),
            spatial_8d_depth_bits: AtomicU32::new(clean.spatial_8d_depth.to_bits()),
            spatial_8d_direction: AtomicU8::new(clean.spatial_8d_direction as u8),
            reverb_mode: AtomicU8::new(clean.reverb_mode as u8),
            reverb_mix_bits: AtomicU32::new(clean.reverb_mix.to_bits()),
            reverb_room_size_bits: AtomicU32::new(clean.reverb_room_size.to_bits()),
            reverb_damping_bits: AtomicU32::new(clean.reverb_damping.to_bits()),
            delay_enabled: AtomicBool::new(clean.delay_enabled),
            delay_time_ms_bits: AtomicU32::new(clean.delay_time_ms.to_bits()),
            delay_feedback_bits: AtomicU32::new(clean.delay_feedback.to_bits()),
            delay_mix_bits: AtomicU32::new(clean.delay_mix.to_bits()),
            delay_ping_pong: AtomicBool::new(clean.delay_ping_pong),
            voice_clarity_enabled: AtomicBool::new(clean.voice_clarity_enabled),
            voice_clarity_amount_bits: AtomicU32::new(clean.voice_clarity_amount.to_bits()),
            crossfeed_enabled: AtomicBool::new(clean.crossfeed_enabled),
            crossfeed_amount_bits: AtomicU32::new(clean.crossfeed_amount.to_bits()),
            loudness_enhancer_enabled: AtomicBool::new(clean.loudness_enhancer_enabled),
            loudness_enhancer_db_bits: AtomicU32::new(clean.loudness_enhancer_db.to_bits()),
        }
    }

    /// Control-thread API: publishes a new clamped snapshot atomically.
    pub fn publish(&self, snapshot: DspParamsSnapshot) -> u64 {
        let clean = snapshot.clamped();
        let _guard = match self.control_writer_lock.lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };
        let next = self.seq_begin.load(Ordering::Relaxed).wrapping_add(1).max(1);
        self.seq_begin.store(next, Ordering::SeqCst);
        fence(Ordering::SeqCst);

        self.effects_enabled
            .store(clean.effects_enabled, Ordering::Relaxed);
        self.eq_enabled.store(clean.eq_enabled, Ordering::Relaxed);
        self.preamp_bits
            .store(clean.preamp_db.to_bits(), Ordering::Relaxed);
        self.auto_headroom_enabled
            .store(clean.auto_headroom_enabled, Ordering::Relaxed);
        self.limiter_enabled
            .store(clean.limiter_enabled, Ordering::Relaxed);
        self.limiter_ceiling_bits
            .store(clean.limiter_ceiling_db.to_bits(), Ordering::Relaxed);
        self.limiter_release_bits
            .store(clean.limiter_release_ms.to_bits(), Ordering::Relaxed);
        self.crossfade_ms_bits
            .store(clean.crossfade_ms.to_bits(), Ordering::Relaxed);
        for (slot, band) in self.bands.iter().zip(clean.bands.iter()) {
            slot.store(*band);
        }

        self.bass_boost_bits
            .store(clean.bass_boost_db.to_bits(), Ordering::Relaxed);
        self.stereo_width_bits
            .store(clean.stereo_width.to_bits(), Ordering::Relaxed);
        self.balance_bits
            .store(clean.balance.to_bits(), Ordering::Relaxed);
        self.spatial_8d_enabled
            .store(clean.spatial_8d_enabled, Ordering::Relaxed);
        self.spatial_8d_period_bits
            .store(clean.spatial_8d_period_sec.to_bits(), Ordering::Relaxed);
        self.spatial_8d_depth_bits
            .store(clean.spatial_8d_depth.to_bits(), Ordering::Relaxed);
        self.spatial_8d_direction
            .store(clean.spatial_8d_direction as u8, Ordering::Relaxed);
        self.reverb_mode
            .store(clean.reverb_mode as u8, Ordering::Relaxed);
        self.reverb_mix_bits
            .store(clean.reverb_mix.to_bits(), Ordering::Relaxed);
        self.reverb_room_size_bits
            .store(clean.reverb_room_size.to_bits(), Ordering::Relaxed);
        self.reverb_damping_bits
            .store(clean.reverb_damping.to_bits(), Ordering::Relaxed);
        self.delay_enabled
            .store(clean.delay_enabled, Ordering::Relaxed);
        self.delay_time_ms_bits
            .store(clean.delay_time_ms.to_bits(), Ordering::Relaxed);
        self.delay_feedback_bits
            .store(clean.delay_feedback.to_bits(), Ordering::Relaxed);
        self.delay_mix_bits
            .store(clean.delay_mix.to_bits(), Ordering::Relaxed);
        self.delay_ping_pong
            .store(clean.delay_ping_pong, Ordering::Relaxed);
        self.voice_clarity_enabled
            .store(clean.voice_clarity_enabled, Ordering::Relaxed);
        self.voice_clarity_amount_bits
            .store(clean.voice_clarity_amount.to_bits(), Ordering::Relaxed);
        self.crossfeed_enabled
            .store(clean.crossfeed_enabled, Ordering::Relaxed);
        self.crossfeed_amount_bits
            .store(clean.crossfeed_amount.to_bits(), Ordering::Relaxed);
        self.loudness_enhancer_enabled
            .store(clean.loudness_enhancer_enabled, Ordering::Relaxed);
        self.loudness_enhancer_db_bits
            .store(clean.loudness_enhancer_db.to_bits(), Ordering::Relaxed);

        self.seq_end.store(next, Ordering::Release);
        next
    }

    /// Audio-thread API: wait-free, lock-free, zero-allocation snapshot poll.
    #[inline]
    pub fn try_read_if_newer(&self, last_seen_seq: &mut u64) -> Option<DspParamsSnapshot> {
        let end_seq = self.seq_end.load(Ordering::Acquire);
        if end_seq == *last_seen_seq || end_seq == 0 {
            return None;
        }

        let snapshot = DspParamsSnapshot {
            effects_enabled: self.effects_enabled.load(Ordering::Relaxed),
            eq_enabled: self.eq_enabled.load(Ordering::Relaxed),
            preamp_db: f32::from_bits(self.preamp_bits.load(Ordering::Relaxed)),
            auto_headroom_enabled: self.auto_headroom_enabled.load(Ordering::Relaxed),
            limiter_enabled: self.limiter_enabled.load(Ordering::Relaxed),
            limiter_ceiling_db: f32::from_bits(self.limiter_ceiling_bits.load(Ordering::Relaxed)),
            limiter_release_ms: f32::from_bits(self.limiter_release_bits.load(Ordering::Relaxed)),
            crossfade_ms: f32::from_bits(self.crossfade_ms_bits.load(Ordering::Relaxed)),
            bands: std::array::from_fn(|i| self.bands[i].load()),
            bass_boost_db: f32::from_bits(self.bass_boost_bits.load(Ordering::Relaxed)),
            stereo_width: f32::from_bits(self.stereo_width_bits.load(Ordering::Relaxed)),
            balance: f32::from_bits(self.balance_bits.load(Ordering::Relaxed)),
            spatial_8d_enabled: self.spatial_8d_enabled.load(Ordering::Relaxed),
            spatial_8d_period_sec: f32::from_bits(
                self.spatial_8d_period_bits.load(Ordering::Relaxed),
            ),
            spatial_8d_depth: f32::from_bits(self.spatial_8d_depth_bits.load(Ordering::Relaxed)),
            spatial_8d_direction: Spatial8dDirection::from_u8(
                self.spatial_8d_direction.load(Ordering::Relaxed),
            ),
            reverb_mode: ReverbMode::from_u8(self.reverb_mode.load(Ordering::Relaxed)),
            reverb_mix: f32::from_bits(self.reverb_mix_bits.load(Ordering::Relaxed)),
            reverb_room_size: f32::from_bits(self.reverb_room_size_bits.load(Ordering::Relaxed)),
            reverb_damping: f32::from_bits(self.reverb_damping_bits.load(Ordering::Relaxed)),
            delay_enabled: self.delay_enabled.load(Ordering::Relaxed),
            delay_time_ms: f32::from_bits(self.delay_time_ms_bits.load(Ordering::Relaxed)),
            delay_feedback: f32::from_bits(self.delay_feedback_bits.load(Ordering::Relaxed)),
            delay_mix: f32::from_bits(self.delay_mix_bits.load(Ordering::Relaxed)),
            delay_ping_pong: self.delay_ping_pong.load(Ordering::Relaxed),
            voice_clarity_enabled: self.voice_clarity_enabled.load(Ordering::Relaxed),
            voice_clarity_amount: f32::from_bits(
                self.voice_clarity_amount_bits.load(Ordering::Relaxed),
            ),
            crossfeed_enabled: self.crossfeed_enabled.load(Ordering::Relaxed),
            crossfeed_amount: f32::from_bits(self.crossfeed_amount_bits.load(Ordering::Relaxed)),
            loudness_enhancer_enabled: self.loudness_enhancer_enabled.load(Ordering::Relaxed),
            loudness_enhancer_db: f32::from_bits(
                self.loudness_enhancer_db_bits.load(Ordering::Relaxed),
            ),
        };

        fence(Ordering::SeqCst);
        let begin_seq = self.seq_begin.load(Ordering::SeqCst);
        if begin_seq != end_seq {
            return None;
        }

        *last_seen_seq = end_seq;
        Some(snapshot.clamped())
    }

    pub fn current_generation(&self) -> u64 {
        self.seq_end.load(Ordering::Acquire)
    }
}
