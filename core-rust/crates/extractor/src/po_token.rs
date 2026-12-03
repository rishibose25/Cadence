use serde::{Deserialize, Serialize};

use crate::profile_pack::ClientProfile;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PoToken {
    pub value: String,
    pub bound_video_id: String,
    pub profile_id: String,
    pub expires_at_epoch_sec: u64,
}

/// Stage S5 attestation hook. No custom BotGuard or attestation emulation may be implemented;
/// only verified maintained providers or NoopPoTokenProvider are permitted behind this trait.
pub trait PoTokenProvider: Send + Sync {
    fn token(&self, video_id: &str, profile: &ClientProfile) -> Option<PoToken>;
}

#[derive(Debug, Default, Clone, Copy)]
pub struct NoopPoTokenProvider;

impl PoTokenProvider for NoopPoTokenProvider {
    fn token(&self, _video_id: &str, _profile: &ClientProfile) -> Option<PoToken> {
        None
    }
}
