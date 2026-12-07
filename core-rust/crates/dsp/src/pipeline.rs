//! Per-player real-time DSP pipeline combining:
//! 1. Preamp + automatic headroom compensation
//! 2. 10-band smoothed RBJ EQ + dedicated low-shelf Bass Boost
//! 3. Tier 2 Podcast Voice Clarity & Loudness Enhancer
//! 4. Stereo Widener (with 120 Hz bass-mono guard) & L/R Balance
//! 5. Tier 2 Headphone Crossfeed (when 8D is off)
//! 6. 8D Spatial Movement (two ±30° virtual sources, 6–30 s LFO, ILD/ITD + head-shadow)
//! 7. Stereo / Ping-Pong Delay
//! 8. Room / Hall Algorithmic Reverb
//! 9. Final stereo-linked brickwall `PeakLimiter` (ALWAYS after all effects)
//! 10. Glitch-free 5–20 ms raised-cosine `BypassCrossfader` (bit-exact bypass when off)
//!
//! Real-time audio guarantee: `process_f32_interleaved`, `process_i16_interleaved`,
//! `sync_from_atomic`, `apply_params`, and `flush` perform ZERO heap allocations,
//! ZERO locks, ZERO logging, and ZERO panics.

use thiserror::Error;

use crate::biquad::{flush_denormal, sanitize_sample, BiquadCoeffs, SmoothedBiquad};
use crate::crossfade::{BypassCrossfader, SmoothedGain};
use crate::delay::StereoDelay;
use crate::effects::{
    CrossfeedProcessor, LoudnessEnhancerProcessor, StereoWidthBalance, VoiceClarityProcessor,
};
use crate::limiter::{db_to_linear, PeakLimiter};
use crate::params::{AtomicDspParamBridge, DspParamsSnapshot, EQ_BAND_COUNT};
use crate::reverb::StereoReverb;
use crate::spatial8d::Spatial8dProcessor;

pub const MIN_SAMPLE_RATE_HZ: u32 = 8_000;
pub const MAX_SAMPLE_RATE_HZ: u32 = 384_000;

/// Typed errors returned by DSP pipeline configuration APIs.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Error)]
pub enum DspError {
    #[error("invalid audio sample rate {0} Hz (supported range: 8000..=384000 Hz)")]
    InvalidSampleRate(u32),
    #[error("unsupported channel count {0} (supported: 1 mono or 2 stereo)")]
    UnsupportedChannelCount(u8),
}

/// Validated PCM stream format configuration for a `DspPipeline`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct AudioFormatConfig {
    pub sample_rate_hz: u32,
    pub channels: u8,
}

impl AudioFormatConfig {
    pub const fn new(sample_rate_hz: u32, channels: u8) -> Self {
        Self {
            sample_rate_hz,
            channels,
        }
    }

    pub fn validate(self) -> Result<Self, DspError> {
        if !(MIN_SAMPLE_RATE_HZ..=MAX_SAMPLE_RATE_HZ).contains(&self.sample_rate_hz) {
            return Err(DspError::InvalidSampleRate(self.sample_rate_hz));
        }
        if self.channels != 1 && self.channels != 2 {
            return Err(DspError::UnsupportedChannelCount(self.channels));
        }
        Ok(self)
    }
}

/// Independent per-player DSP processing pipeline.
#[derive(Debug, Clone)]
pub struct DspPipeline {
    sample_rate_hz: u32,
    channels: u8,
    active_params: DspParamsSnapshot,
    last_atomic_seq: u64,
    bands: [SmoothedBiquad; EQ_BAND_COUNT],
    bass_boost: SmoothedBiquad,
    preamp_gain: SmoothedGain,
    auto_headroom_db: f64,
    voice_clarity: VoiceClarityProcessor,
    loudness_enhancer: LoudnessEnhancerProcessor,
    width_balance: StereoWidthBalance,
    crossfeed: CrossfeedProcessor,
    spatial_8d: Spatial8dProcessor,
    delay: StereoDelay,
    reverb: StereoReverb,
    limiter: PeakLimiter,
    crossfader: BypassCrossfader,
}

impl DspPipeline {
    /// Creates a new DSP pipeline in bit-exact bypass (`effects_enabled = false`).
    pub fn new(config: AudioFormatConfig) -> Result<Self, DspError> {
        let valid = config.validate()?;
        let sr = valid.sample_rate_hz;
        Ok(Self {
            sample_rate_hz: sr,
            channels: valid.channels,
            active_params: DspParamsSnapshot::default(),
            last_atomic_seq: 0,
            bands: [SmoothedBiquad::new(); EQ_BAND_COUNT],
            bass_boost: SmoothedBiquad::new(),
            preamp_gain: SmoothedGain::new(1.0),
            auto_headroom_db: 0.0,
            voice_clarity: VoiceClarityProcessor::new(sr),
            loudness_enhancer: LoudnessEnhancerProcessor::new(sr),
            width_balance: StereoWidthBalance::new(sr),
            crossfeed: CrossfeedProcessor::new(sr),
            spatial_8d: Spatial8dProcessor::new(sr),
            delay: StereoDelay::new(sr),
            reverb: StereoReverb::new(sr),
            limiter: PeakLimiter::new(sr),
            crossfader: BypassCrossfader::new(false),
        })
    }

    #[inline]
    pub fn sample_rate_hz(&self) -> u32 {
        self.sample_rate_hz
    }

    #[inline]
    pub fn channels(&self) -> u8 {
        self.channels
    }

    #[inline]
    pub fn active_params(&self) -> DspParamsSnapshot {
        self.active_params
    }

    #[inline]
    pub fn is_bit_exact_bypass(&self) -> bool {
        self.crossfader.is_bit_exact_bypass()
    }

    #[inline]
    pub fn is_processing_active(&self) -> bool {
        !self.is_bit_exact_bypass()
    }

    #[inline]
    pub fn current_auto_headroom_db(&self) -> f64 {
        self.auto_headroom_db
    }

    #[inline]
    pub fn current_limiter_reduction_db(&self) -> f64 {
        self.limiter.current_gain_reduction_db()
    }

    pub fn target_eq_magnitude_db(&self, freq_hz: f64) -> f64 {
        let mut coeffs = [BiquadCoeffs::unity(); EQ_BAND_COUNT];
        for (dst, band) in coeffs.iter_mut().zip(self.bands.iter()) {
            *dst = band.target_coeffs();
        }
        crate::params::cascade_magnitude_db(&coeffs, freq_hz, f64::from(self.sample_rate_hz))
    }

    /// Reconfigures the pipeline for a new sample rate or channel layout, re-sizing
    /// internal delay/reverb/ITD buffers once on the configuration path and flushing state.
    pub fn reconfigure(&mut self, config: AudioFormatConfig) -> Result<(), DspError> {
        let valid = config.validate()?;
        self.sample_rate_hz = valid.sample_rate_hz;
        self.channels = valid.channels;

        let sr = self.sample_rate_hz;
        let sr_f64 = f64::from(sr);
        let coeffs = self.active_params.design_eq_coeffs(sr_f64);
        for (band, coeff) in self.bands.iter_mut().zip(coeffs.iter()) {
            band.snap_to(*coeff);
        }
        self.bass_boost
            .snap_to(self.active_params.design_bass_boost_coeff(sr_f64));

        self.auto_headroom_db = self.active_params.compute_auto_headroom_db(&coeffs, sr_f64);
        let total_preamp_db = f64::from(self.active_params.preamp_db) + self.auto_headroom_db;
        self.preamp_gain.snap(db_to_linear(total_preamp_db));

        self.voice_clarity.set_sample_rate(sr);
        self.loudness_enhancer.set_sample_rate(sr);
        self.width_balance.set_sample_rate(sr);
        self.crossfeed.set_sample_rate(sr);
        self.spatial_8d.set_sample_rate(sr);
        self.delay.set_sample_rate(sr);
        self.reverb.set_sample_rate(sr);
        self.configure_b3_stages(&self.active_params.clone());

        self.limiter
            .set_sample_rate(sr, self.active_params.limiter_release_ms);
        self.limiter.configure(
            self.active_params.limiter_enabled,
            self.active_params.limiter_ceiling_db,
            self.active_params.limiter_release_ms,
        );

        self.flush();
        Ok(())
    }

    /// Resets all filter delay lines, effect ring buffers, and limiter envelope with zero allocations.
    pub fn flush(&mut self) {
        for band in &mut self.bands {
            band.reset_state();
        }
        self.bass_boost.reset_state();
        self.voice_clarity.reset();
        self.loudness_enhancer.reset();
        self.width_balance.reset();
        self.crossfeed.reset();
        self.spatial_8d.reset();
        self.delay.reset();
        self.reverb.reset();
        self.limiter.reset();
    }

    /// Wait-free audio-thread poll: pulls the latest snapshot from `bridge` if newer
    /// and applies it smoothly.
    #[inline]
    pub fn sync_from_atomic(&mut self, bridge: &AtomicDspParamBridge) -> bool {
        if let Some(snapshot) = bridge.try_read_if_newer(&mut self.last_atomic_seq) {
            self.apply_params(snapshot);
            true
        } else {
            false
        }
    }

    /// Applies a parameter snapshot smoothly without audible clicks or heap allocations.
    pub fn apply_params(&mut self, snapshot: DspParamsSnapshot) {
        let clean = snapshot.clamped();
        let sr_f64 = f64::from(self.sample_rate_hz);
        let was_bypassed = self.crossfader.is_bit_exact_bypass();

        self.active_params = clean;
        self.crossfader
            .set_target(clean.effects_enabled, self.sample_rate_hz, clean.crossfade_ms);

        if !clean.effects_enabled {
            return;
        }

        let coeffs = clean.design_eq_coeffs(sr_f64);
        let bass_coeff = clean.design_bass_boost_coeff(sr_f64);
        self.auto_headroom_db = clean.compute_auto_headroom_db(&coeffs, sr_f64);
        let total_preamp_linear = db_to_linear(f64::from(clean.preamp_db) + self.auto_headroom_db);

        self.configure_b3_stages(&clean);
        self.limiter.configure(
            clean.limiter_enabled,
            clean.limiter_ceiling_db,
            clean.limiter_release_ms,
        );

        if was_bypassed {
            self.flush();
            for (band, coeff) in self.bands.iter_mut().zip(coeffs.iter()) {
                band.snap_to(*coeff);
            }
            self.bass_boost.snap_to(bass_coeff);
            self.preamp_gain.snap(total_preamp_linear);
        } else {
            let ramp_frames = self.crossfade_frames(clean.crossfade_ms);
            for (band, coeff) in self.bands.iter_mut().zip(coeffs.iter()) {
                band.set_target(*coeff, ramp_frames);
            }
            self.bass_boost.set_target(bass_coeff, ramp_frames);
            self.preamp_gain.set_target(total_preamp_linear, ramp_frames);
        }
    }

    /// Immediately snaps all stages and bypass state to `snapshot` without ramping.
    pub fn apply_params_immediate(&mut self, snapshot: DspParamsSnapshot) {
        let clean = snapshot.clamped();
        let sr_f64 = f64::from(self.sample_rate_hz);
        self.active_params = clean;

        let coeffs = clean.design_eq_coeffs(sr_f64);
        for (band, coeff) in self.bands.iter_mut().zip(coeffs.iter()) {
            band.snap_to(*coeff);
        }
        self.bass_boost
            .snap_to(clean.design_bass_boost_coeff(sr_f64));

        self.auto_headroom_db = clean.compute_auto_headroom_db(&coeffs, sr_f64);
        let total_preamp_linear = db_to_linear(f64::from(clean.preamp_db) + self.auto_headroom_db);
        self.preamp_gain.snap(total_preamp_linear);

        self.configure_b3_stages(&clean);
        self.limiter.configure(
            clean.limiter_enabled,
            clean.limiter_ceiling_db,
            clean.limiter_release_ms,
        );
        self.crossfader.snap(clean.effects_enabled);
    }

    fn configure_b3_stages(&mut self, clean: &DspParamsSnapshot) {
        self.voice_clarity
            .configure(clean.voice_clarity_enabled, clean.voice_clarity_amount);
        self.loudness_enhancer
            .configure(clean.loudness_enhancer_enabled, clean.loudness_enhancer_db);
        self.width_balance
            .configure(clean.stereo_width, clean.balance);
        self.crossfeed
            .configure(clean.crossfeed_enabled, clean.crossfeed_amount);
        self.spatial_8d.configure(
            clean.spatial_8d_enabled,
            clean.spatial_8d_period_sec,
            clean.spatial_8d_depth,
            clean.spatial_8d_direction,
        );
        self.delay.configure(
            clean.delay_enabled,
            clean.delay_time_ms,
            clean.delay_feedback,
            clean.delay_mix,
            clean.delay_ping_pong,
        );
        self.reverb.configure(
            clean.reverb_mode,
            clean.reverb_mix,
            clean.reverb_room_size,
            clean.reverb_damping,
        );
    }

    pub fn process_f32_interleaved(&mut self, samples: &mut [f32]) {
        if self.crossfader.is_bit_exact_bypass() || samples.is_empty() {
            return;
        }

        if self.channels == 1 {
            for sample in samples.iter_mut() {
                if self.crossfader.is_bit_exact_bypass() {
                    return;
                }
                let raw_dry = *sample;
                let dry = sanitize_sample(raw_dry);
                let wet = self.process_mono_frame(dry);
                let mix = self.crossfader.next_wet_mix();
                *sample = blend_f32(raw_dry, dry, wet, mix);
            }
        } else {
            for frame in samples.chunks_exact_mut(2) {
                if self.crossfader.is_bit_exact_bypass() {
                    return;
                }
                let raw_l = frame[0];
                let raw_r = frame[1];
                let dry_l = sanitize_sample(raw_l);
                let dry_r = sanitize_sample(raw_r);
                let (wet_l, wet_r) = self.process_stereo_frame(dry_l, dry_r);
                let mix = self.crossfader.next_wet_mix();
                frame[0] = blend_f32(raw_l, dry_l, wet_l, mix);
                frame[1] = blend_f32(raw_r, dry_r, wet_r, mix);
            }
        }
    }

    pub fn process_i16_interleaved(&mut self, samples: &mut [i16]) {
        if self.crossfader.is_bit_exact_bypass() || samples.is_empty() {
            return;
        }

        const I16_TO_F64: f64 = 1.0 / 32_768.0;

        if self.channels == 1 {
            for sample in samples.iter_mut() {
                if self.crossfader.is_bit_exact_bypass() {
                    return;
                }
                let raw_dry = *sample;
                let dry = f64::from(raw_dry) * I16_TO_F64;
                let wet = self.process_mono_frame(dry);
                let mix = self.crossfader.next_wet_mix();
                *sample = blend_i16(raw_dry, dry, wet, mix);
            }
        } else {
            for frame in samples.chunks_exact_mut(2) {
                if self.crossfader.is_bit_exact_bypass() {
                    return;
                }
                let raw_l = frame[0];
                let raw_r = frame[1];
                let dry_l = f64::from(raw_l) * I16_TO_F64;
                let dry_r = f64::from(raw_r) * I16_TO_F64;
                let (wet_l, wet_r) = self.process_stereo_frame(dry_l, dry_r);
                let mix = self.crossfader.next_wet_mix();
                frame[0] = blend_i16(raw_l, dry_l, wet_l, mix);
                frame[1] = blend_i16(raw_r, dry_r, wet_r, mix);
            }
        }
    }

    #[inline]
    fn process_mono_frame(&mut self, dry: f64) -> f64 {
        let gain = self.preamp_gain.next();
        let mut s = flush_denormal(dry * gain);
        for band in &mut self.bands {
            s = band.process_mono(s);
        }
        s = self.bass_boost.process_mono(s);
        s = self.voice_clarity.process_mono(s);
        s = self.loudness_enhancer.process_mono(s);
        s = self.delay.process_mono(s);
        s = self.reverb.process_mono(s);
        // PeakLimiter is ALWAYS the final processing stage before bypass crossfader.
        self.limiter.process_mono(s)
    }

    #[inline]
    fn process_stereo_frame(&mut self, dry_l: f64, dry_r: f64) -> (f64, f64) {
        let gain = self.preamp_gain.next();
        let mut l = flush_denormal(dry_l * gain);
        let mut r = flush_denormal(dry_r * gain);
        for band in &mut self.bands {
            (l, r) = band.process_stereo(l, r);
        }
        (l, r) = self.bass_boost.process_stereo(l, r);
        (l, r) = self.voice_clarity.process_stereo(l, r);
        (l, r) = self.loudness_enhancer.process_stereo(l, r);
        (l, r) = self.width_balance.process_stereo(l, r);
        if self.spatial_8d.is_active() {
            (l, r) = self.spatial_8d.process_stereo(l, r);
        } else if self.crossfeed.is_active() {
            (l, r) = self.crossfeed.process_stereo(l, r);
        }
        (l, r) = self.delay.process_stereo(l, r);
        (l, r) = self.reverb.process_stereo(l, r);
        // PeakLimiter is ALWAYS the final processing stage before bypass crossfader.
        self.limiter.process_stereo(l, r)
    }

    #[inline]
    fn crossfade_frames(&self, crossfade_ms: f32) -> u32 {
        let ms = if crossfade_ms.is_finite() {
            f64::from(crossfade_ms.clamp(5.0, 20.0))
        } else {
            12.0
        };
        ((f64::from(self.sample_rate_hz) * ms) / 1000.0)
            .round()
            .max(1.0) as u32
    }
}

#[inline]
fn blend_f32(raw_dry: f32, dry: f64, wet: f64, mix: f64) -> f32 {
    if mix <= 0.0 {
        return if raw_dry.is_finite() { raw_dry } else { 0.0 };
    }
    let out = if mix >= 1.0 {
        wet
    } else {
        dry + (wet - dry) * mix
    };
    flush_denormal(out) as f32
}

#[inline]
fn blend_i16(raw_dry: i16, dry: f64, wet: f64, mix: f64) -> i16 {
    if mix <= 0.0 {
        return raw_dry;
    }
    let out = if mix >= 1.0 {
        wet
    } else {
        dry + (wet - dry) * mix
    };
    f64_to_i16(flush_denormal(out))
}

#[inline]
fn f64_to_i16(sample: f64) -> i16 {
    if !sample.is_finite() {
        return 0;
    }
    (sample * 32_768.0)
        .round()
        .clamp(f64::from(i16::MIN), f64::from(i16::MAX)) as i16
}
