use std::collections::{BTreeMap, HashMap};
use std::sync::{Arc, Condvar, Mutex};

use crate::error::ExtractorError;
use crate::po_token::{PoToken, PoTokenProvider};
use crate::profile_pack::{
    validate_https_playback_uri, ClientProfile, ProfileCircuitBreaker, ProfilePack,
    ProfilePackValidator,
};
use crate::types::{
    AdaptiveAudioCandidate, AudioQualityPreference, CodecPreference, ExtractionStrategy,
    PlayerResponseEnvelope, ResolveRequest, ResolvedStream, ResolverKind, StageId,
};

const MAX_RESOLVED_CACHE_ENTRIES: usize = 256;

/// Outcome of acquiring S0 in-flight de-duplication ownership for a resolution key.
pub enum InFlightOutcome {
    Leader(InFlightLeaderGuard),
    Joined(Result<ResolvedStream, ExtractorError>),
}

#[derive(Debug)]
struct InFlightSlot {
    done: Mutex<Option<Result<ResolvedStream, ExtractorError>>>,
    cv: Condvar,
}

impl InFlightSlot {
    fn new() -> Self {
        Self {
            done: Mutex::new(None),
            cv: Condvar::new(),
        }
    }

    fn complete(&self, result: Result<ResolvedStream, ExtractorError>) {
        if let Ok(mut guard) = self.done.lock() {
            *guard = Some(result);
            self.cv.notify_all();
        }
    }

    fn wait(&self) -> Result<ResolvedStream, ExtractorError> {
        let mut guard = match self.done.lock() {
            Ok(g) => g,
            Err(_) => return Err(ExtractorError::Unknown),
        };
        while guard.is_none() {
            guard = match self.cv.wait(guard) {
                Ok(g) => g,
                Err(_) => return Err(ExtractorError::Unknown),
            };
        }
        guard.clone().unwrap_or(Err(ExtractorError::Unknown))
    }
}

/// RAII guard guaranteeing in-flight waiters are always unblocked even on early error returns.
pub struct InFlightLeaderGuard {
    key: String,
    slot: Arc<InFlightSlot>,
    registry: Arc<Mutex<HashMap<String, Arc<InFlightSlot>>>>,
    finished: bool,
}

impl InFlightLeaderGuard {
    pub fn finish(mut self, result: &Result<ResolvedStream, ExtractorError>) {
        self.finished = true;
        if let Ok(mut reg) = self.registry.lock() {
            reg.remove(&self.key);
        }
        self.slot.complete(result.clone());
    }
}

impl Drop for InFlightLeaderGuard {
    fn drop(&mut self) {
        if !self.finished {
            if let Ok(mut reg) = self.registry.lock() {
                reg.remove(&self.key);
            }
            self.slot.complete(Err(ExtractorError::Unknown));
        }
    }
}

/// Top-level abstraction shared between on-device extraction and server resolution.
pub trait StreamResolver: Send + Sync {
    fn strategy_id(&self) -> ResolverKind;
    fn resolve(&self, request: &ResolveRequest) -> Result<ResolvedStream, ExtractorError>;
}

/// S0: Gate (setting + network + offline + resolved-URL cache + in-flight de-duplication hook).
pub trait GateStage: Send + Sync {
    fn check_gate(
        &self,
        request: &ResolveRequest,
    ) -> Result<Option<ResolvedStream>, ExtractorError>;
    fn store_cache(&self, key: &str, stream: ResolvedStream);
    fn acquire_in_flight(&self, _key: &str) -> InFlightOutcome {
        InFlightOutcome::Leader(InFlightLeaderGuard {
            key: String::new(),
            slot: Arc::new(InFlightSlot::new()),
            registry: Arc::new(Mutex::new(HashMap::new())),
            finished: true,
        })
    }
}

/// S1: Ordered profile selection from validated signed ProfilePack.
pub trait ProfileSelectionStage: Send + Sync {
    fn select_profiles<'a>(
        &self,
        pack: &'a ProfilePack,
        now_epoch_sec: u64,
    ) -> Result<Vec<&'a ClientProfile>, ExtractorError>;
}

/// S2: Player request execution + playability mapping.
pub trait PlayerRequestStage: Send + Sync {
    fn fetch_player(
        &self,
        request: &ResolveRequest,
        profile: &ClientProfile,
        po_token: Option<&PoToken>,
    ) -> Result<PlayerResponseEnvelope, ExtractorError>;
}

/// S3: Adaptive audio-only manifest selection.
pub trait ManifestParseStage: Send + Sync {
    fn select_audio_candidate<'a>(
        &self,
        envelope: &'a PlayerResponseEnvelope,
        quality: AudioQualityPreference,
        codec_pref: CodecPreference,
    ) -> Result<&'a AdaptiveAudioCandidate, ExtractorError>;
}

/// S4: URL finalization / validation stage.
pub trait UrlFinalizationStage: Send + Sync {
    fn finalize_url(
        &self,
        candidate: &AdaptiveAudioCandidate,
        player_script_url: Option<&str>,
    ) -> Result<String, ExtractorError>;
}

/// S6: Handoff mapping to identical `ResolvedStream` contract.
pub trait HandoffStage: Send + Sync {
    fn build_resolved_stream(
        &self,
        url: String,
        candidate: &AdaptiveAudioCandidate,
        envelope: &PlayerResponseEnvelope,
        profile: &ClientProfile,
        now_epoch_sec: u64,
    ) -> ResolvedStream;
}

#[derive(Debug, Default)]
pub struct DefaultGateStage {
    cache: Mutex<HashMap<String, ResolvedStream>>,
    in_flight: Arc<Mutex<HashMap<String, Arc<InFlightSlot>>>>,
}

impl DefaultGateStage {
    pub fn cache_key(request: &ResolveRequest) -> String {
        format!(
            "{}:{:?}:{:?}:{}",
            request.video_id, request.quality, request.codec_preference, request.region_gl
        )
    }

    pub fn in_flight_count(&self) -> usize {
        self.in_flight.lock().map(|g| g.len()).unwrap_or(0)
    }
}

impl GateStage for DefaultGateStage {
    fn check_gate(
        &self,
        request: &ResolveRequest,
    ) -> Result<Option<ResolvedStream>, ExtractorError> {
        if request.video_id.trim().is_empty() {
            return Err(ExtractorError::PlayabilityBlocked(
                "Missing video identifier".to_string(),
            ));
        }
        // Enforce music-only policy before attempting any resolution.
        if !request.is_music_track {
            return Err(ExtractorError::PlayabilityBlocked(
                "Non-music result blocked by music-only policy".to_string(),
            ));
        }
        if request.offline_mode || !request.network_available {
            return Err(ExtractorError::NetworkError);
        }
        let key = Self::cache_key(request);
        if let Ok(mut guard) = self.cache.lock() {
            if let Some(cached) = guard.get(&key) {
                if cached.expires_at > request.now_epoch_sec.saturating_add(30) {
                    return Ok(Some(cached.clone()));
                }
                guard.remove(&key);
            }
        }
        Ok(None)
    }

    fn store_cache(&self, key: &str, stream: ResolvedStream) {
        if let Ok(mut guard) = self.cache.lock() {
            if guard.len() >= MAX_RESOLVED_CACHE_ENTRIES && !guard.contains_key(key) {
                if let Some(oldest_key) = guard
                    .iter()
                    .min_by_key(|(_, entry)| entry.expires_at)
                    .map(|(k, _)| k.clone())
                {
                    guard.remove(&oldest_key);
                }
            }
            guard.insert(key.to_string(), stream);
        }
    }

    fn acquire_in_flight(&self, key: &str) -> InFlightOutcome {
        let maybe_wait_slot: Option<Arc<InFlightSlot>> = {
            let mut reg = match self.in_flight.lock() {
                Ok(g) => g,
                Err(_) => {
                    return InFlightOutcome::Leader(InFlightLeaderGuard {
                        key: key.to_string(),
                        slot: Arc::new(InFlightSlot::new()),
                        registry: Arc::clone(&self.in_flight),
                        finished: true,
                    });
                }
            };
            if let Some(existing) = reg.get(key) {
                Some(Arc::clone(existing))
            } else {
                let slot = Arc::new(InFlightSlot::new());
                reg.insert(key.to_string(), Arc::clone(&slot));
                return InFlightOutcome::Leader(InFlightLeaderGuard {
                    key: key.to_string(),
                    slot,
                    registry: Arc::clone(&self.in_flight),
                    finished: false,
                });
            }
        };
        match maybe_wait_slot {
            Some(slot) => InFlightOutcome::Joined(slot.wait()),
            None => InFlightOutcome::Joined(Err(ExtractorError::Unknown)),
        }
    }
}

#[derive(Debug, Default)]
pub struct DefaultProfileSelectionStage {
    pub min_pack_version: u32,
}

impl ProfileSelectionStage for DefaultProfileSelectionStage {
    fn select_profiles<'a>(
        &self,
        pack: &'a ProfilePack,
        now_epoch_sec: u64,
    ) -> Result<Vec<&'a ClientProfile>, ExtractorError> {
        let validator = ProfilePackValidator {
            min_accepted_pack_version: self.min_pack_version,
        };
        validator.validate(pack, now_epoch_sec)?;
        Ok(validator.ordered_profiles(pack))
    }
}

/// Maps raw InnerTube playability strings cleanly without bypassing age/region/login controls.
pub fn map_playability_error(status: &str, reason: Option<&str>) -> Result<(), ExtractorError> {
    match status.trim().to_ascii_uppercase().as_str() {
        "OK" => Ok(()),
        "LOGIN_REQUIRED" => {
            let lower = reason.unwrap_or_default().to_ascii_lowercase();
            if lower.contains("age") {
                Err(ExtractorError::AgeRestricted)
            } else {
                Err(ExtractorError::LoginRequired)
            }
        }
        "AGE_RESTRICTED" | "AGE_VERIFICATION_REQUIRED" => Err(ExtractorError::AgeRestricted),
        "UNPLAYABLE" => {
            let msg = reason.unwrap_or_default().to_ascii_lowercase();
            if msg.contains("country") || msg.contains("region") || msg.contains("territory") {
                Err(ExtractorError::RegionBlocked)
            } else {
                Err(ExtractorError::PlayabilityBlocked(
                    reason.unwrap_or("UNPLAYABLE").to_string(),
                ))
            }
        }
        "REGION_BLOCKED" | "GEO_BLOCKED" => Err(ExtractorError::RegionBlocked),
        "ERROR" => Err(ExtractorError::PlayabilityBlocked(
            reason.unwrap_or("ERROR").to_string(),
        )),
        other => Err(ExtractorError::PlayabilityBlocked(other.to_string())),
    }
}

#[derive(Debug, Default)]
pub struct DefaultManifestParseStage;

impl ManifestParseStage for DefaultManifestParseStage {
    fn select_audio_candidate<'a>(
        &self,
        envelope: &'a PlayerResponseEnvelope,
        quality: AudioQualityPreference,
        codec_pref: CodecPreference,
    ) -> Result<&'a AdaptiveAudioCandidate, ExtractorError> {
        map_playability_error(
            &envelope.playability.status,
            envelope.playability.reason.as_deref(),
        )?;

        let mut audio_only: Vec<&AdaptiveAudioCandidate> = envelope
            .adaptive_formats
            .iter()
            .filter(|f| f.mime_type.to_ascii_lowercase().starts_with("audio/"))
            .collect();

        if audio_only.is_empty() {
            return Err(ExtractorError::NoDirectUrl);
        }

        let target_kbps: u32 = match quality {
            AudioQualityPreference::Low => 64_000,
            AudioQualityPreference::Normal => 128_000,
            AudioQualityPreference::High => 192_000,
            AudioQualityPreference::Max => 320_000,
        };

        audio_only.sort_by_key(|c| {
            let codec_bonus: i64 = match codec_pref {
                CodecPreference::PreferOpus => {
                    if c.mime_type.to_ascii_lowercase().contains("opus") {
                        0
                    } else {
                        100_000
                    }
                }
                CodecPreference::PreferAac => {
                    if c.mime_type.to_ascii_lowercase().contains("mp4a")
                        || c.mime_type.to_ascii_lowercase().contains("aac")
                    {
                        0
                    } else {
                        100_000
                    }
                }
                CodecPreference::Auto => {
                    if c.mime_type.to_ascii_lowercase().contains("opus") {
                        0
                    } else {
                        10_000
                    }
                }
            };
            let bitrate_delta = if quality == AudioQualityPreference::Max {
                -(c.bitrate as i64)
            } else {
                (c.bitrate as i64 - target_kbps as i64).abs()
            };
            (codec_bonus, bitrate_delta)
        });

        Ok(audio_only[0])
    }
}

#[derive(Debug, Default)]
pub struct DefaultHandoffStage;

impl HandoffStage for DefaultHandoffStage {
    fn build_resolved_stream(
        &self,
        url: String,
        candidate: &AdaptiveAudioCandidate,
        envelope: &PlayerResponseEnvelope,
        profile: &ClientProfile,
        now_epoch_sec: u64,
    ) -> ResolvedStream {
        let mime_clean = candidate
            .mime_type
            .split(';')
            .next()
            .unwrap_or("audio/webm")
            .trim()
            .to_string();
        let codec = extract_codec_label(&candidate.mime_type);
        let ttl = envelope.expires_in_seconds.unwrap_or(18_000);
        let mut headers = BTreeMap::new();
        headers.insert("User-Agent".to_string(), profile.user_agent.clone());

        ResolvedStream {
            url,
            headers,
            mime: mime_clean,
            codec,
            bitrate: candidate.bitrate,
            sample_rate: candidate.sample_rate,
            loudness_db: candidate.loudness_db.or(envelope.loudness_db),
            content_length: candidate.content_length,
            expires_at: now_epoch_sec.saturating_add(ttl),
            resolver: ResolverKind::OnDeviceInnerTube,
            client_profile: profile.profile_id.clone(),
        }
    }
}

fn extract_codec_label(mime_type: &str) -> String {
    let lower = mime_type.to_ascii_lowercase();
    if lower.contains("opus") {
        "opus".to_string()
    } else if lower.contains("mp4a.40.5") {
        "he-aac".to_string()
    } else if lower.contains("mp4a") || lower.contains("aac") {
        "aac".to_string()
    } else if lower.contains("vorbis") {
        "vorbis".to_string()
    } else if lower.contains("flac") {
        "flac".to_string()
    } else {
        "audio".to_string()
    }
}

#[derive(Debug, Clone, Default)]
pub struct StageMetricRecord {
    pub last_stage: Option<StageId>,
    pub attempts: u32,
}

/// Orchestrates S0–S6 traits while deferring live network / JS VM / PO-token to 11b–11e.
pub struct PipelineOrchestrator<G, P, R, M, U, H, T> {
    pub gate: G,
    pub profile_selector: P,
    pub player_requester: R,
    pub manifest_parser: M,
    pub url_finalizer: U,
    pub handoff: H,
    pub po_token_provider: T,
    pub pack: ProfilePack,
    pub circuit_breaker: Mutex<ProfileCircuitBreaker>,
}

impl<G, P, R, M, U, H, T> PipelineOrchestrator<G, P, R, M, U, H, T>
where
    G: GateStage,
    P: ProfileSelectionStage,
    R: PlayerRequestStage,
    M: ManifestParseStage,
    U: UrlFinalizationStage,
    H: HandoffStage,
    T: PoTokenProvider,
{
    pub fn resolve_with_pack(&self, request: &ResolveRequest) -> Result<ResolvedStream, ExtractorError> {
        if let Some(cached) = self.gate.check_gate(request)? {
            return Ok(cached);
        }

        let cache_key = DefaultGateStage::cache_key(request);
        let leader = match self.gate.acquire_in_flight(&cache_key) {
            InFlightOutcome::Leader(guard) => guard,
            InFlightOutcome::Joined(joined_res) => return joined_res,
        };

        // Re-check cache after acquiring leader slot in case an earlier leader just populated it.
        if let Some(cached) = self.gate.check_gate(request)? {
            let ok = Ok(cached);
            leader.finish(&ok);
            return ok;
        }

        let outcome = self.execute_stages(request, &cache_key);
        leader.finish(&outcome);
        outcome
    }

    fn execute_stages(
        &self,
        request: &ResolveRequest,
        cache_key: &str,
    ) -> Result<ResolvedStream, ExtractorError> {
        let ordered = self
            .profile_selector
            .select_profiles(&self.pack, request.now_epoch_sec)?;

        let mut last_err = ExtractorError::ProfileExpired;
        for profile in ordered {
            let is_open = self
                .circuit_breaker
                .lock()
                .map(|cb| cb.is_available(&profile.profile_id, request.now_epoch_sec))
                .unwrap_or(true);
            if !is_open {
                continue;
            }

            let po_token = self.po_token_provider.token(&request.video_id, profile);
            if profile.requires_po_token && po_token.is_none() {
                last_err = ExtractorError::PoTokenRequired;
                if let Ok(mut cb) = self.circuit_breaker.lock() {
                    cb.record_failure(&profile.profile_id, request.now_epoch_sec);
                }
                continue;
            }

            let envelope = match self
                .player_requester
                .fetch_player(request, profile, po_token.as_ref())
            {
                Ok(env) => env,
                Err(err) => {
                    if err.is_terminal_policy_block() || !err.triggers_profile_fallback() && matches!(err, ExtractorError::AuthorizationDenied(_)) {
                        return Err(err);
                    }
                    if let Ok(mut cb) = self.circuit_breaker.lock() {
                        cb.record_failure(&profile.profile_id, request.now_epoch_sec);
                    }
                    last_err = err;
                    continue;
                }
            };

            let candidate = match self.manifest_parser.select_audio_candidate(
                &envelope,
                request.quality,
                request.codec_preference,
            ) {
                Ok(c) => c,
                Err(err) => {
                    if err.is_terminal_policy_block() {
                        return Err(err);
                    }
                    if let Ok(mut cb) = self.circuit_breaker.lock() {
                        cb.record_failure(&profile.profile_id, request.now_epoch_sec);
                    }
                    last_err = err;
                    continue;
                }
            };

            let finalized_url = match self
                .url_finalizer
                .finalize_url(candidate, envelope.player_script_url.as_deref())
            {
                Ok(u) => u,
                Err(err) => {
                    if err.is_terminal_policy_block() {
                        return Err(err);
                    }
                    if let Ok(mut cb) = self.circuit_breaker.lock() {
                        cb.record_failure(&profile.profile_id, request.now_epoch_sec);
                    }
                    last_err = err;
                    continue;
                }
            };

            let url = validate_https_playback_uri(&finalized_url, &self.pack.allowed_playback_hosts)?;

            if let Ok(mut cb) = self.circuit_breaker.lock() {
                cb.record_success(&profile.profile_id);
            }
            let stream = self.handoff.build_resolved_stream(
                url,
                candidate,
                &envelope,
                profile,
                request.now_epoch_sec,
            );
            self.gate.store_cache(cache_key, stream.clone());
            return Ok(stream);
        }

        Err(last_err)
    }
}
