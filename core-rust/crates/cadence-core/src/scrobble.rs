use serde::{Deserialize, Serialize};

use crate::error::CoreError;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct ScrobbleTrack {
    pub track_id: String,
    pub artist: String,
    pub title: String,
    pub album: String,
    pub duration_seconds: u32,
    pub timestamp_epoch_sec: u64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct ScrobbleDecision {
    pub eligible: bool,
    pub threshold_ms: u64,
    pub reason: String,
}

pub trait Scrobbler: Send + Sync {
    fn update_now_playing(&self, track: &ScrobbleTrack) -> Result<(), CoreError>;
    fn scrobble(&self, track: &ScrobbleTrack, listened_ms: u64) -> Result<bool, CoreError>;
}

/// Evaluates canonical AudioScrobbler / Last.fm scrobbling thresholds:
/// - Track must be longer than 30 seconds (`duration_seconds >= 30`)
/// - Track must be played for at least 50% of duration OR at least 4 minutes (`240_000 ms`).
pub fn evaluate_scrobble_eligibility(duration_seconds: u32, listened_ms: u64) -> ScrobbleDecision {
    if duration_seconds < 30 {
        return ScrobbleDecision {
            eligible: false,
            threshold_ms: 0,
            reason: "Tracks under 30 seconds are not eligible for scrobbling".to_string(),
        };
    }

    let half_duration_ms = u64::from(duration_seconds).saturating_mul(500);
    let threshold_ms = half_duration_ms.min(240_000);
    let eligible = listened_ms >= threshold_ms;

    ScrobbleDecision {
        eligible,
        threshold_ms,
        reason: if eligible {
            "Threshold met".to_string()
        } else {
            format!(
                "Listened {listened_ms}ms of required {threshold_ms}ms threshold"
            )
        },
    }
}

#[derive(Default)]
pub struct InMemoryScrobbler {
    submitted: std::sync::Mutex<Vec<ScrobbleTrack>>,
}

impl InMemoryScrobbler {
    pub fn submitted_count(&self) -> usize {
        self.submitted.lock().map(|g| g.len()).unwrap_or(0)
    }
}

impl Scrobbler for InMemoryScrobbler {
    fn update_now_playing(&self, track: &ScrobbleTrack) -> Result<(), CoreError> {
        if track.title.trim().is_empty() || track.artist.trim().is_empty() {
            return Err(CoreError::EmptyCaller);
        }
        Ok(())
    }

    fn scrobble(&self, track: &ScrobbleTrack, listened_ms: u64) -> Result<bool, CoreError> {
        let decision = evaluate_scrobble_eligibility(track.duration_seconds, listened_ms);
        if !decision.eligible {
            return Ok(false);
        }
        if let Ok(mut guard) = self.submitted.lock() {
            guard.push(track.clone());
        }
        Ok(true)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_short_tracks_under_30_seconds() {
        let decision = evaluate_scrobble_eligibility(25, 25_000);
        assert!(!decision.eligible);
    }

    #[test]
    fn enforces_half_duration_or_four_minute_cap() {
        // 3:00 (180s) -> threshold is 90_000 ms
        assert!(!evaluate_scrobble_eligibility(180, 89_000).eligible);
        assert!(evaluate_scrobble_eligibility(180, 90_000).eligible);

        // 10:00 (600s) -> capped at 4 minutes (240_000 ms)
        assert!(!evaluate_scrobble_eligibility(600, 239_000).eligible);
        assert!(evaluate_scrobble_eligibility(600, 240_000).eligible);
    }

    #[test]
    fn in_memory_scrobbler_records_only_eligible_listens() {
        let scrobbler = InMemoryScrobbler::default();
        let track = ScrobbleTrack {
            track_id: "sample:t1".to_string(),
            artist: "Kestrel".to_string(),
            title: "Rain on Concrete".to_string(),
            album: "Midnight Echo".to_string(),
            duration_seconds: 200,
            timestamp_epoch_sec: 1_700_000_000,
        };
        scrobbler.update_now_playing(&track).expect("now playing");
        assert!(!scrobbler.scrobble(&track, 50_000).expect("scrobble check"));
        assert!(scrobbler.scrobble(&track, 105_000).expect("scrobble accept"));
        assert_eq!(scrobbler.submitted_count(), 1);
    }
}
