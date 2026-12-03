use serde::{Deserialize, Serialize};
use thiserror::Error;

/// Typed error surface across stages S0–S6 of the Phase 11 on-device extraction pipeline.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Error)]
#[serde(tag = "code", content = "detail", rename_all = "snake_case")]
pub enum ExtractorError {
    #[error("network transport error")]
    NetworkError,
    #[error("authorization denied by provider (HTTP {0})")]
    AuthorizationDenied(u16),
    #[error("playback descriptor expired; refresh via authorized endpoint")]
    Expired,
    #[error("sign-in is required by provider")]
    LoginRequired,
    #[error("content is age-restricted and will not be bypassed")]
    AgeRestricted,
    #[error("content is unavailable in the active region")]
    RegionBlocked,
    #[error("invalid or disallowed playback host: {0}")]
    InvalidPlaybackHost(String),
    #[error("playability blocked: {0}")]
    PlayabilityBlocked(String),
    #[error("proof-of-origin token required")]
    PoTokenRequired,
    #[error("no direct audio stream URL present in manifest")]
    NoDirectUrl,
    #[error("signature cipher or throttle transform failed")]
    CipherFailed,
    #[error("profile pack expired or unsupported")]
    ProfileExpired,
    #[error("provider rate limit exceeded")]
    RateLimited,
    #[error("unknown extractor failure")]
    Unknown,
}

impl ExtractorError {
    pub fn triggers_profile_fallback(&self) -> bool {
        if self.is_terminal_policy_block() {
            return false;
        }
        matches!(
            self,
            Self::PoTokenRequired
                | Self::CipherFailed
                | Self::NoDirectUrl
                | Self::ProfileExpired
                | Self::RateLimited
        )
    }

    pub fn triggers_server_fallback(&self) -> bool {
        if self.is_terminal_policy_block() {
            return false;
        }
        matches!(
            self,
            Self::NetworkError
                | Self::PoTokenRequired
                | Self::CipherFailed
                | Self::NoDirectUrl
                | Self::ProfileExpired
                | Self::RateLimited
                | Self::Unknown
                | Self::Expired
        )
    }

    pub fn is_terminal_policy_block(&self) -> bool {
        matches!(
            self,
            Self::AuthorizationDenied(_)
                | Self::LoginRequired
                | Self::AgeRestricted
                | Self::RegionBlocked
                | Self::InvalidPlaybackHost(_)
                | Self::PlayabilityBlocked(_)
        )
    }
}
