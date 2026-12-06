use std::f32::consts::FRAC_PI_2;

use serde::{Deserialize, Serialize};

use crate::dsp::biquad::soft_limit;

pub const DJ_MIN_DURATION_MS: u32 = 2_000;
pub const DJ_MAX_DURATION_MS: u32 = 12_000;
pub const DJ_MIN_BPM_CONFIDENCE: f32 = 0.65;
pub const DJ_MIN_SAFE_BPM: f32 = 60.0;
pub const DJ_MAX_SAFE_BPM: f32 = 200.0;
pub const DJ_MIN_TEMPO_RATIO: f32 = 0.92;
pub const DJ_MAX_TEMPO_RATIO: f32 = 1.08;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, uniffi::Enum)]
#[serde(rename_all = "snake_case")]
pub enum DjTransitionMode {
    Normal,
    Crossfade,
    BpmAware,
}

#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct TempoEstimate {
    pub bpm: f32,
    /// Confidence in `0.0..=1.0`. Values below `DJ_MIN_BPM_CONFIDENCE` are treated as unreliable.
    pub confidence: f32,
}

impl TempoEstimate {
    pub fn unavailable() -> Self {
        Self {
            bpm: 0.0,
            confidence: 0.0,
        }
    }

    pub fn is_reliable(self) -> bool {
        self.bpm.is_finite()
            && self.confidence.is_finite()
            && self.bpm >= DJ_MIN_SAFE_BPM
            && self.bpm <= DJ_MAX_SAFE_BPM
            && self.confidence >= DJ_MIN_BPM_CONFIDENCE
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct DjTransitionPlan {
    pub effective_mode: DjTransitionMode,
    pub duration_ms: u32,
    pub beat_matched: bool,
    pub playback_rate_ratio: f32,
    pub fallback_reason: Option<String>,
}

/// Plans a DJ transition between two local or authorized tracks.
///
/// Only enables BPM-aware alignment when BOTH tracks have a reliable tempo estimate
/// within a musically safe ratio (`0.92..=1.08`). Otherwise falls back cleanly to a
/// smooth equal-power crossfade and explicitly reports `beat_matched = false`.
pub fn plan_dj_transition(
    requested_mode: DjTransitionMode,
    duration_ms: u32,
    outgoing_tempo: Option<TempoEstimate>,
    incoming_tempo: Option<TempoEstimate>,
) -> DjTransitionPlan {
    if requested_mode == DjTransitionMode::Normal || duration_ms == 0 {
        return DjTransitionPlan {
            effective_mode: DjTransitionMode::Normal,
            duration_ms: 0,
            beat_matched: false,
            playback_rate_ratio: 1.0,
            fallback_reason: None,
        };
    }

    let clamped_ms = duration_ms.clamp(DJ_MIN_DURATION_MS, DJ_MAX_DURATION_MS);

    if requested_mode == DjTransitionMode::Crossfade {
        return DjTransitionPlan {
            effective_mode: DjTransitionMode::Crossfade,
            duration_ms: clamped_ms,
            beat_matched: false,
            playback_rate_ratio: 1.0,
            fallback_reason: None,
        };
    }

    let (Some(out_t), Some(in_t)) = (outgoing_tempo, incoming_tempo) else {
        return DjTransitionPlan {
            effective_mode: DjTransitionMode::Crossfade,
            duration_ms: clamped_ms,
            beat_matched: false,
            playback_rate_ratio: 1.0,
            fallback_reason: Some("Tempo metadata unavailable; using equal-power crossfade".to_string()),
        };
    };

    if !out_t.is_reliable() || !in_t.is_reliable() {
        return DjTransitionPlan {
            effective_mode: DjTransitionMode::Crossfade,
            duration_ms: clamped_ms,
            beat_matched: false,
            playback_rate_ratio: 1.0,
            fallback_reason: Some("Low tempo confidence; using equal-power crossfade".to_string()),
        };
    }

    let ratio = out_t.bpm / in_t.bpm;
    if !(DJ_MIN_TEMPO_RATIO..=DJ_MAX_TEMPO_RATIO).contains(&ratio) {
        return DjTransitionPlan {
            effective_mode: DjTransitionMode::Crossfade,
            duration_ms: clamped_ms,
            beat_matched: false,
            playback_rate_ratio: 1.0,
            fallback_reason: Some("Tempo gap too wide for beat match; using equal-power crossfade".to_string()),
        };
    }

    DjTransitionPlan {
        effective_mode: DjTransitionMode::BpmAware,
        duration_ms: clamped_ms,
        beat_matched: true,
        playback_rate_ratio: ratio,
        fallback_reason: None,
    }
}

/// Lightweight onset-envelope autocorrelation tempo estimator for local PCM audio.
/// Returns `confidence = 0.0` whenever the excerpt is silent, too short, or lacks clear periodicity.
pub fn estimate_tempo_from_pcm(mono_samples: &[f32], sample_rate_hz: u32) -> TempoEstimate {
    let sr = sample_rate_hz.max(8_000) as usize;
    let hop = (sr / 100).max(1); // ~10 ms envelope frames (100 Hz envelope rate)
    let env_rate = sr as f32 / hop as f32;
    let frame_count = mono_samples.len() / hop;
    if frame_count < 250 {
        return TempoEstimate::unavailable();
    }

    let mut energies = Vec::with_capacity(frame_count);
    for f in 0..frame_count {
        let slice = &mono_samples[f * hop..(f + 1) * hop];
        let rms = (slice.iter().map(|s| s * s).sum::<f32>() / slice.len() as f32).sqrt();
        energies.push(rms);
    }

    let mut onsets = Vec::with_capacity(frame_count);
    onsets.push(0.0f32);
    for i in 1..frame_count {
        onsets.push((energies[i] - energies[i - 1]).max(0.0));
    }

    let mean = onsets.iter().sum::<f32>() / onsets.len() as f32;
    if mean < 1e-4 {
        return TempoEstimate::unavailable();
    }
    let mut centered: Vec<f32> = onsets.into_iter().map(|x| x - mean).collect();
    let zero_lag: f32 = centered.iter().map(|x| x * x).sum();
    if zero_lag <= 1e-6 {
        return TempoEstimate::unavailable();
    }
    for x in &mut centered {
        *x /= zero_lag.sqrt();
    }

    let min_lag = ((env_rate * 60.0) / DJ_MAX_SAFE_BPM).round().max(1.0) as usize;
    let max_lag = ((env_rate * 60.0) / DJ_MIN_SAFE_BPM)
        .round()
        .min((centered.len() / 2) as f32) as usize;
    if max_lag <= min_lag {
        return TempoEstimate::unavailable();
    }

    let mut best_lag = min_lag;
    let mut best_corr = 0.0f32;
    for lag in min_lag..=max_lag {
        let mut corr = 0.0f32;
        for i in 0..(centered.len() - lag) {
            corr += centered[i] * centered[i + lag];
        }
        if corr > best_corr {
            best_corr = corr;
            best_lag = lag;
        }
    }

    let bpm = (env_rate * 60.0) / best_lag as f32;
    let confidence = best_corr.clamp(0.0, 1.0);
    TempoEstimate { bpm, confidence }
}

/// Mixes two overlapping stereo blocks using equal-power gains with headroom protection
/// and smooth soft-limiting so overlapping hot signals never clip (`|sample| <= 1.0`).
pub fn mix_dj_overlap_block(
    outgoing: &[f32],
    incoming: &[f32],
    start_progress: f32,
    end_progress: f32,
    out_buf: &mut Vec<f32>,
) {
    let frames = (outgoing.len() / 2).min(incoming.len() / 2);
    out_buf.clear();
    out_buf.reserve(frames * 2);
    if frames == 0 {
        return;
    }

    let p0 = start_progress.clamp(0.0, 1.0);
    let p1 = end_progress.clamp(0.0, 1.0);
    let denom = frames.saturating_sub(1).max(1) as f32;

    for f in 0..frames {
        let t = f as f32 / denom;
        let progress = (p0 + (p1 - p0) * t).clamp(0.0, 1.0);
        let angle = progress * FRAC_PI_2;
        let out_gain = angle.cos();
        let in_gain = angle.sin();
        // Normalize worst-case correlated overlap sum (cos + sin peaks at sqrt(2) at p=0.5)
        // so full-scale signals never clip while preserving perceived loudness.
        let sum_gain = (out_gain + in_gain).max(1.0);
        let headroom = 1.0 / (1.0 + 0.35 * (sum_gain - 1.0));

        let idx = f * 2;
        let mixed_l = (outgoing[idx] * out_gain + incoming[idx] * in_gain) * headroom;
        let mixed_r = (outgoing[idx + 1] * out_gain + incoming[idx + 1] * in_gain) * headroom;
        out_buf.push(soft_limit(mixed_l));
        out_buf.push(soft_limit(mixed_r));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normal_mode_disables_dj_transitions() {
        let plan = plan_dj_transition(DjTransitionMode::Normal, 6_000, None, None);
        assert_eq!(plan.effective_mode, DjTransitionMode::Normal);
        assert_eq!(plan.duration_ms, 0);
        assert!(!plan.beat_matched);
    }

    #[test]
    fn bpm_aware_falls_back_cleanly_when_tempo_missing_or_unreliable() {
        let missing = plan_dj_transition(DjTransitionMode::BpmAware, 6_000, None, None);
        assert_eq!(missing.effective_mode, DjTransitionMode::Crossfade);
        assert!(!missing.beat_matched);
        assert!(missing.fallback_reason.is_some());

        let low_conf = plan_dj_transition(
            DjTransitionMode::BpmAware,
            6_000,
            Some(TempoEstimate { bpm: 124.0, confidence: 0.30 }),
            Some(TempoEstimate { bpm: 126.0, confidence: 0.85 }),
        );
        assert_eq!(low_conf.effective_mode, DjTransitionMode::Crossfade);
        assert!(!low_conf.beat_matched);

        let too_far = plan_dj_transition(
            DjTransitionMode::BpmAware,
            6_000,
            Some(TempoEstimate { bpm: 90.0, confidence: 0.90 }),
            Some(TempoEstimate { bpm: 140.0, confidence: 0.90 }),
        );
        assert_eq!(too_far.effective_mode, DjTransitionMode::Crossfade);
        assert!(!too_far.beat_matched);
    }

    #[test]
    fn bpm_aware_matches_only_when_both_tracks_reliable_and_close() {
        let plan = plan_dj_transition(
            DjTransitionMode::BpmAware,
            8_000,
            Some(TempoEstimate { bpm: 124.0, confidence: 0.88 }),
            Some(TempoEstimate { bpm: 120.0, confidence: 0.82 }),
        );
        assert_eq!(plan.effective_mode, DjTransitionMode::BpmAware);
        assert!(plan.beat_matched);
        assert!((plan.playback_rate_ratio - (124.0 / 120.0)).abs() < 1e-4);
        assert!(plan.fallback_reason.is_none());
    }

    #[test]
    fn overlap_mixer_prevents_clipping_on_full_scale_signals() {
        let outgoing = vec![1.0f32; 64];
        let incoming = vec![1.0f32; 64];
        let mut mixed = Vec::new();
        mix_dj_overlap_block(&outgoing, &incoming, 0.0, 1.0, &mut mixed);
        assert_eq!(mixed.len(), 64);
        assert!(mixed.iter().all(|s| s.is_finite() && s.abs() <= 1.0));
    }
}
