use std::f32::consts::FRAC_PI_2;

use serde::{Deserialize, Serialize};

use crate::dsp::biquad::soft_limit;

#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct TempoEstimate {
    pub bpm: Option<f32>,
    pub reliable: bool,
}

impl Default for TempoEstimate {
    fn default() -> Self {
        Self {
            bpm: None,
            reliable: false,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, uniffi::Enum)]
#[serde(rename_all = "snake_case")]
pub enum DjTransitionKind {
    NormalPlayback,
    Crossfade,
    BpmAlignedCrossfade,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct DjTransitionPlan {
    pub kind: DjTransitionKind,
    pub duration_ms: u32,
    pub start_offset_ms: u32,
    pub beat_matched: bool,
}

impl TempoEstimate {
    pub fn is_usable(self) -> bool {
        match self.bpm {
            Some(bpm) if self.reliable && bpm.is_finite() && (60.0..=200.0).contains(&bpm) => true,
            _ => false,
        }
    }
}

/// Plans a DJ transition between two local/authorized tracks.
///
/// Uses BPM-aware beat-grid alignment ONLY when reliable tempo metadata exists
/// for both tracks; otherwise falls back cleanly to a regular smooth equal-power
/// crossfade without implying beat matching.
pub fn plan_dj_transition(
    dj_enabled: bool,
    requested_duration_ms: u32,
    bpm_align_requested: bool,
    outgoing: TempoEstimate,
    incoming: TempoEstimate,
) -> DjTransitionPlan {
    if !dj_enabled || requested_duration_ms == 0 {
        return DjTransitionPlan {
            kind: DjTransitionKind::NormalPlayback,
            duration_ms: 0,
            start_offset_ms: 0,
            beat_matched: false,
        };
    }

    let clamped_duration = requested_duration_ms.clamp(1_000, 16_000);
    if bpm_align_requested && outgoing.is_usable() && incoming.is_usable() {
        if let (Some(out_bpm), Some(in_bpm)) = (outgoing.bpm, incoming.bpm) {
            let ratio = (out_bpm / in_bpm).max(in_bpm / out_bpm);
            if ratio <= 1.35 {
                let beat_ms = (60_000.0 / out_bpm).round().clamp(300.0, 1_000.0) as u32;
                let quantized_duration = ((clamped_duration / beat_ms).max(2) * beat_ms).clamp(1_000, 16_000);
                return DjTransitionPlan {
                    kind: DjTransitionKind::BpmAlignedCrossfade,
                    duration_ms: quantized_duration,
                    start_offset_ms: beat_ms,
                    beat_matched: true,
                };
            }
        }
    }

    DjTransitionPlan {
        kind: DjTransitionKind::Crossfade,
        duration_ms: clamped_duration,
        start_offset_ms: 0,
        beat_matched: false,
    }
}

#[inline]
pub fn dj_equal_power_gains(progress: f32) -> (f32, f32) {
    let p = progress.clamp(0.0, 1.0);
    let angle = p * FRAC_PI_2;
    (angle.cos(), angle.sin())
}

/// Mixes outgoing & incoming stereo buffers with equal-power crossfade and headroom limiting
/// so overlapping peaks never clip.
pub fn mix_dj_crossfade_block(
    outgoing_interleaved: &[f32],
    incoming_interleaved: &[f32],
    start_progress: f32,
    end_progress: f32,
    out_interleaved: &mut Vec<f32>,
) {
    out_interleaved.clear();
    let total_frames = outgoing_interleaved.len().min(incoming_interleaved.len()) / 2;
    if total_frames == 0 {
        return;
    }
    out_interleaved.reserve(total_frames * 2);

    for frame in 0..total_frames {
        let frac = if total_frames <= 1 {
            1.0
        } else {
            frame as f32 / (total_frames - 1) as f32
        };
        let p = (start_progress + (end_progress - start_progress) * frac).clamp(0.0, 1.0);
        let (out_gain, in_gain) = dj_equal_power_gains(p);
        let idx = frame * 2;
        out_interleaved.push(soft_limit(
            outgoing_interleaved[idx] * out_gain + incoming_interleaved[idx] * in_gain,
        ));
        out_interleaved.push(soft_limit(
            outgoing_interleaved[idx + 1] * out_gain + incoming_interleaved[idx + 1] * in_gain,
        ));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normal_playback_disables_dj_transitions() {
        let plan = plan_dj_transition(
            false,
            8_000,
            true,
            TempoEstimate {
                bpm: Some(124.0),
                reliable: true,
            },
            TempoEstimate {
                bpm: Some(124.0),
                reliable: true,
            },
        );
        assert_eq!(plan.kind, DjTransitionKind::NormalPlayback);
        assert_eq!(plan.duration_ms, 0);
        assert!(!plan.beat_matched);
    }

    #[test]
    fn missing_or_unreliable_tempo_falls_back_to_regular_crossfade() {
        let missing = plan_dj_transition(
            true,
            6_000,
            true,
            TempoEstimate {
                bpm: Some(120.0),
                reliable: true,
            },
            TempoEstimate::default(),
        );
        assert_eq!(missing.kind, DjTransitionKind::Crossfade);
        assert_eq!(missing.duration_ms, 6_000);
        assert!(!missing.beat_matched);

        let unreliable = plan_dj_transition(
            true,
            6_000,
            true,
            TempoEstimate {
                bpm: Some(120.0),
                reliable: false,
            },
            TempoEstimate {
                bpm: Some(122.0),
                reliable: true,
            },
        );
        assert_eq!(unreliable.kind, DjTransitionKind::Crossfade);
        assert!(!unreliable.beat_matched);
    }

    #[test]
    fn reliable_tempo_produces_bpm_aligned_crossfade_plan() {
        let plan = plan_dj_transition(
            true,
            6_000,
            true,
            TempoEstimate {
                bpm: Some(120.0),
                reliable: true,
            },
            TempoEstimate {
                bpm: Some(122.0),
                reliable: true,
            },
        );
        assert_eq!(plan.kind, DjTransitionKind::BpmAlignedCrossfade);
        assert!(plan.beat_matched);
        assert_eq!(plan.start_offset_ms, 500);
        assert_eq!(plan.duration_ms % 500, 0);
    }

    #[test]
    fn crossfade_overlap_never_clips_full_scale_tracks() {
        let out_sig = vec![1.0f32; 64];
        let in_sig = vec![1.0f32; 64];
        let mut mixed = Vec::new();
        mix_dj_crossfade_block(&out_sig, &in_sig, 0.0, 1.0, &mut mixed);
        assert_eq!(mixed.len(), 64);
        assert!(mixed.iter().all(|s| s.is_finite() && s.abs() <= 1.0));
    }
}
