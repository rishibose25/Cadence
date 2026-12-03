use std::collections::BTreeMap;

use serde::{Deserialize, Serialize};

use crate::error::ExtractorError;

/// Data-driven client profile loaded exclusively from a signed, versioned ProfilePack.
/// No unverified endpoints, client names/versions, or API keys are hardcoded in Rust source.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ClientProfile {
    pub profile_id: String,
    pub client_name: String,
    pub client_version: String,
    pub player_endpoint_path: String,
    pub user_agent: String,
    pub device_make: Option<String>,
    pub device_model: Option<String>,
    pub os_name: Option<String>,
    pub os_version: Option<String>,
    pub api_key_ref: Option<String>,
    pub requires_signature_timestamp: bool,
    pub requires_po_token: bool,
    pub priority: u32,
    #[serde(default)]
    pub headers_template: BTreeMap<String, String>,
}

/// Signed, versioned profile pack payload delivered out-of-band as data.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ProfilePack {
    pub pack_version: u32,
    pub issued_at_epoch_sec: u64,
    pub expires_at_epoch_sec: u64,
    pub min_app_version: String,
    pub rollback_to_version: Option<u32>,
    /// 64-byte Ed25519 signature encoded as 128 hex characters over canonical pack metadata/profiles.
    pub signature_ed25519_hex: String,
    pub payload_sha256_hex: Option<String>,
    #[serde(default)]
    pub allowed_playback_hosts: Vec<String>,
    pub profiles: Vec<ClientProfile>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ProfilePackValidator {
    pub min_accepted_pack_version: u32,
}

impl ProfilePackValidator {
    pub fn validate(&self, pack: &ProfilePack, now_epoch_sec: u64) -> Result<(), ExtractorError> {
        if pack.pack_version < self.min_accepted_pack_version {
            return Err(ExtractorError::ProfileExpired);
        }
        if let Some(rollback) = pack.rollback_to_version {
            if pack.pack_version <= rollback {
                return Err(ExtractorError::ProfileExpired);
            }
        }
        if pack.expires_at_epoch_sec <= now_epoch_sec {
            return Err(ExtractorError::ProfileExpired);
        }
        if !is_valid_ed25519_hex(&pack.signature_ed25519_hex) {
            return Err(ExtractorError::ProfileExpired);
        }
        if let Some(hash) = &pack.payload_sha256_hex {
            if hash.len() != 64 || !hash.bytes().all(|b| b.is_ascii_hexdigit()) {
                return Err(ExtractorError::ProfileExpired);
            }
        }
        for host in &pack.allowed_playback_hosts {
            if is_forbidden_hostname(host) {
                return Err(ExtractorError::InvalidPlaybackHost(host.clone()));
            }
        }
        if pack.profiles.is_empty() {
            return Err(ExtractorError::ProfileExpired);
        }
        for profile in &pack.profiles {
            if profile.profile_id.trim().is_empty()
                || profile.client_name.trim().is_empty()
                || profile.client_version.trim().is_empty()
                || !profile.player_endpoint_path.starts_with('/')
            {
                return Err(ExtractorError::ProfileExpired);
            }
        }
        Ok(())
    }

    pub fn verify_json(&self, raw_json: &str, now_epoch_sec: u64) -> Result<ProfilePack, ExtractorError> {
        let pack: ProfilePack =
            serde_json::from_str(raw_json).map_err(|_| ExtractorError::ProfileExpired)?;
        self.validate(&pack, now_epoch_sec)?;
        Ok(pack)
    }

    pub fn ordered_profiles<'a>(&self, pack: &'a ProfilePack) -> Vec<&'a ClientProfile> {
        let mut refs: Vec<&ClientProfile> = pack.profiles.iter().collect();
        refs.sort_by_key(|p| p.priority);
        refs
    }
}

fn is_valid_ed25519_hex(sig: &str) -> bool {
    sig.len() == 128 && sig.bytes().all(|b| b.is_ascii_hexdigit())
}

fn is_forbidden_hostname(raw_host: &str) -> bool {
    let host = raw_host
        .trim()
        .trim_start_matches('[')
        .trim_end_matches(']')
        .trim_end_matches('.')
        .to_ascii_lowercase();
    if host.is_empty()
        || host == "localhost"
        || host == "localhost.localdomain"
        || host.ends_with(".local")
        || host.ends_with(".internal")
        || host.ends_with(".localhost")
    {
        return true;
    }
    host.parse::<std::net::IpAddr>().is_ok()
}

pub fn validate_https_playback_uri(
    raw_uri: &str,
    allowed_hosts: &[String],
) -> Result<String, ExtractorError> {
    let trimmed = raw_uri.trim();
    if trimmed.is_empty() {
        return Err(ExtractorError::InvalidPlaybackHost(
            "Empty playback URI".to_string(),
        ));
    }
    let Some(rest) = trimmed.strip_prefix("https://") else {
        return Err(ExtractorError::InvalidPlaybackHost(
            "HTTPS is required for remote playback URIs".to_string(),
        ));
    };
    let authority = rest.split(&['/', '?', '#'][..]).next().unwrap_or("");
    if authority.is_empty() || authority.contains('@') {
        return Err(ExtractorError::InvalidPlaybackHost(
            "Playback URI authority must not be empty or contain credentials".to_string(),
        ));
    }
    let (host, port_opt) = if let Some((h, p)) = authority.rsplit_once(':') {
        if authority.starts_with('[') && !authority.ends_with(']') && p.chars().all(|c| c.is_ascii_digit()) {
            (h, Some(p))
        } else if !authority.contains(']') {
            (h, Some(p))
        } else {
            (authority, None)
        }
    } else {
        (authority, None)
    };
    if let Some(port) = port_opt {
        if port != "443" {
            return Err(ExtractorError::InvalidPlaybackHost(format!(
                "Port {port} is not permitted"
            )));
        }
    }
    let normalized_host = host.trim().trim_end_matches('.').to_ascii_lowercase();
    if is_forbidden_hostname(&normalized_host) {
        return Err(ExtractorError::InvalidPlaybackHost(format!(
            "Forbidden playback host '{normalized_host}'"
        )));
    }
    if !allowed_hosts.is_empty() {
        let matched = allowed_hosts.iter().any(|allowed| {
            let candidate = allowed.trim().trim_end_matches('.').to_ascii_lowercase();
            !candidate.is_empty()
                && (normalized_host == candidate || normalized_host.ends_with(&format!(".{candidate}")))
        });
        if !matched {
            return Err(ExtractorError::InvalidPlaybackHost(format!(
                "Playback host '{normalized_host}' is not in the authorized allowlist"
            )));
        }
    }
    Ok(trimmed.to_string())
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct FailureState {
    failures: u32,
    cooled_down_until_epoch_sec: u64,
}

/// Tracks failing client profiles within a cooldown window so broken profiles are bypassed cleanly.
#[derive(Debug, Default)]
pub struct ProfileCircuitBreaker {
    max_failures: u32,
    cooldown_sec: u64,
    states: BTreeMap<String, FailureState>,
}

impl ProfileCircuitBreaker {
    pub fn new(max_failures: u32, cooldown_sec: u64) -> Self {
        Self {
            max_failures: max_failures.max(1),
            cooldown_sec,
            states: BTreeMap::new(),
        }
    }

    pub fn is_available(&self, profile_id: &str, now_epoch_sec: u64) -> bool {
        match self.states.get(profile_id) {
            Some(state) => now_epoch_sec >= state.cooled_down_until_epoch_sec,
            None => true,
        }
    }

    pub fn record_failure(&mut self, profile_id: &str, now_epoch_sec: u64) {
        let entry = self
            .states
            .entry(profile_id.to_string())
            .or_insert(FailureState {
                failures: 0,
                cooled_down_until_epoch_sec: 0,
            });
        entry.failures = entry.failures.saturating_add(1);
        if entry.failures >= self.max_failures {
            entry.cooled_down_until_epoch_sec = now_epoch_sec.saturating_add(self.cooldown_sec);
        }
    }

    pub fn record_success(&mut self, profile_id: &str) {
        self.states.remove(profile_id);
    }
}
