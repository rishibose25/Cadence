use std::collections::BTreeMap;

use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ResolverKind {
    OnDeviceInnerTube,
    Server,
    LocalFile,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum StageId {
    S0Gate,
    S1ProfileSelection,
    S2PlayerRequest,
    S3ManifestParse,
    S4UrlFinalization,
    S5Attestation,
    S6Handoff,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum AudioQualityPreference {
    Low,
    Normal,
    High,
    Max,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum CodecPreference {
    Auto,
    PreferOpus,
    PreferAac,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ResolveRequest {
    pub video_id: String,
    pub is_music_track: bool,
    pub quality: AudioQualityPreference,
    pub codec_preference: CodecPreference,
    pub region_gl: String,
    pub language_hl: String,
    pub network_available: bool,
    pub offline_mode: bool,
    pub strategy: ExtractionStrategy,
    pub now_epoch_sec: u64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ExtractionStrategy {
    ServerFirst,
    LocalOrAuthorizedOnly,
    OnDeviceFirst,
    OnDeviceOnly,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct ResolvedStream {
    pub url: String,
    pub headers: BTreeMap<String, String>,
    pub mime: String,
    pub codec: String,
    pub bitrate: u32,
    pub sample_rate: Option<u32>,
    pub loudness_db: Option<f32>,
    pub content_length: Option<u64>,
    pub expires_at: u64,
    pub resolver: ResolverKind,
    pub client_profile: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PlayabilityVerdict {
    pub status: String,
    pub reason: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct AdaptiveAudioCandidate {
    pub itag: u32,
    pub url: Option<String>,
    pub signature_cipher: Option<String>,
    pub mime_type: String,
    pub bitrate: u32,
    pub sample_rate: Option<u32>,
    pub content_length: Option<u64>,
    pub duration_ms: Option<u64>,
    pub loudness_db: Option<f32>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct PlayerResponseEnvelope {
    pub playability: PlayabilityVerdict,
    pub loudness_db: Option<f32>,
    pub adaptive_formats: Vec<AdaptiveAudioCandidate>,
    pub player_script_url: Option<String>,
    pub expires_in_seconds: Option<u64>,
}

/// Redacts sensitive query parameters (signatures, tokens, requester IP) before logging
/// or including stream diagnostic details in any export.
pub fn redact_stream_url(raw_url: &str) -> String {
    let Some((base, query)) = raw_url.split_once('?') else {
        return raw_url.to_string();
    };
    let redacted_params: Vec<String> = query
        .split('&')
        .filter(|pair| !pair.is_empty())
        .map(|pair| {
            let Some((key, value)) = pair.split_once('=') else {
                return pair.to_string();
            };
            let lower = key.to_ascii_lowercase();
            let is_sensitive = matches!(
                lower.as_str(),
                "sig"
                    | "signature"
                    | "lsig"
                    | "s"
                    | "n"
                    | "ip"
                    | "ipbits"
                    | "pot"
                    | "token"
                    | "auth"
                    | "key"
                    | "cookie"
                    | "expire"
                    | "expires"
                    | "x-amz-signature"
                    | "x-amz-credential"
                    | "x-amz-security-token"
                    | "x-goog-signature"
                    | "key-pair-id"
                    | "policy"
            );
            if is_sensitive && !value.is_empty() {
                format!("{key}=[REDACTED]")
            } else {
                format!("{key}={value}")
            }
        })
        .collect();
    if redacted_params.is_empty() {
        base.to_string()
    } else {
        format!("{base}?{}", redacted_params.join("&"))
    }
}

/// Redacts authorization/cookie headers from diagnostic snapshots.
pub fn redact_headers(headers: &BTreeMap<String, String>) -> BTreeMap<String, String> {
    headers
        .iter()
        .map(|(k, v)| {
            let lower = k.to_ascii_lowercase();
            if lower.contains("cookie")
                || lower.contains("auth")
                || lower.contains("token")
                || lower.contains("key")
            {
                (k.clone(), "[REDACTED]".to_string())
            } else {
                (k.clone(), v.clone())
            }
        })
        .collect()
}
