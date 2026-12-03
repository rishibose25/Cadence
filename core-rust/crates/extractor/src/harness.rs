use crate::error::ExtractorError;
use crate::pipeline::{PlayerRequestStage, UrlFinalizationStage};
use crate::po_token::PoToken;
use crate::profile_pack::ClientProfile;
use crate::types::{AdaptiveAudioCandidate, PlayerResponseEnvelope, ResolveRequest};

/// Deterministic fixture harness for Phase 11a contract verification without live YouTube calls.
pub struct FixturePlayerRequester {
    pub response: Result<PlayerResponseEnvelope, ExtractorError>,
}

impl PlayerRequestStage for FixturePlayerRequester {
    fn fetch_player(
        &self,
        _request: &ResolveRequest,
        _profile: &ClientProfile,
        _po_token: Option<&PoToken>,
    ) -> Result<PlayerResponseEnvelope, ExtractorError> {
        self.response.clone()
    }
}

#[derive(Debug, Default)]
pub struct DirectUrlOnlyFinalizer;

impl UrlFinalizationStage for DirectUrlOnlyFinalizer {
    fn finalize_url(
        &self,
        candidate: &AdaptiveAudioCandidate,
        _player_script_url: Option<&str>,
    ) -> Result<String, ExtractorError> {
        if let Some(url) = &candidate.url {
            if !url.trim().is_empty() {
                return Ok(url.clone());
            }
        }
        if candidate.signature_cipher.is_some() {
            return Err(ExtractorError::CipherFailed);
        }
        Err(ExtractorError::NoDirectUrl)
    }
}

#[cfg(test)]
mod tests {
    use std::collections::BTreeMap;
    use std::sync::Mutex;

    use super::*;
    use crate::pipeline::{
        DefaultGateStage, DefaultHandoffStage, DefaultManifestParseStage,
        DefaultProfileSelectionStage, PipelineOrchestrator,
    };
    use crate::po_token::NoopPoTokenProvider;
    use crate::profile_pack::{ProfileCircuitBreaker, ProfilePack, ProfilePackValidator};
    use crate::spec::{SpecStatus, PIPELINE_SPEC_TABLE};
    use crate::types::{
        redact_headers, redact_stream_url, AudioQualityPreference, CodecPreference,
        ExtractionStrategy, PlayabilityVerdict, ResolverKind,
    };

    fn sample_pack(pack_version: u32, expires_at_epoch_sec: u64, requires_po_token: bool) -> ProfilePack {
        ProfilePack {
            pack_version,
            issued_at_epoch_sec: 1_700_000_000,
            expires_at_epoch_sec,
            min_app_version: "1.0.0".to_string(),
            rollback_to_version: Some(1),
            signature_ed25519_hex: "a".repeat(128),
            payload_sha256_hex: Some("b".repeat(64)),
            allowed_playback_hosts: vec!["fixture.example".to_string()],
            profiles: vec![ClientProfile {
                profile_id: "fixture_profile_1".to_string(),
                client_name: "FIXTURE_CLIENT".to_string(),
                client_version: "0.0.1-fixture".to_string(),
                player_endpoint_path: "/fixture/player".to_string(),
                user_agent: "CadenceFixture/1.0".to_string(),
                device_make: Some("Generic".to_string()),
                device_model: Some("Fixture".to_string()),
                os_name: Some("Android".to_string()),
                os_version: Some("14".to_string()),
                api_key_ref: None,
                requires_signature_timestamp: false,
                requires_po_token,
                priority: 1,
                headers_template: BTreeMap::new(),
            }],
        }
    }

    fn base_request(now: u64) -> ResolveRequest {
        ResolveRequest {
            video_id: "fixture_vid_01".to_string(),
            is_music_track: true,
            quality: AudioQualityPreference::High,
            codec_preference: CodecPreference::PreferOpus,
            region_gl: "US".to_string(),
            language_hl: "en".to_string(),
            network_available: true,
            offline_mode: false,
            strategy: ExtractionStrategy::OnDeviceFirst,
            now_epoch_sec: now,
        }
    }

    fn sample_envelope() -> PlayerResponseEnvelope {
        PlayerResponseEnvelope {
            playability: PlayabilityVerdict {
                status: "OK".to_string(),
                reason: None,
            },
            loudness_db: Some(-4.2),
            player_script_url: None,
            expires_in_seconds: Some(3600),
            adaptive_formats: vec![
                // Video+Audio combined format must be ignored by S3
                AdaptiveAudioCandidate {
                    itag: 18,
                    url: Some("https://fixture.example/video.mp4".to_string()),
                    signature_cipher: None,
                    mime_type: "video/mp4; codecs=\"avc1.42001E, mp4a.40.2\"".to_string(),
                    bitrate: 500_000,
                    sample_rate: Some(44_100),
                    content_length: Some(5_000_000),
                    duration_ms: Some(180_000),
                    loudness_db: None,
                },
                AdaptiveAudioCandidate {
                    itag: 140,
                    url: Some("https://fixture.example/audio.m4a?sig=SECRET123&ip=192.0.2.1".to_string()),
                    signature_cipher: None,
                    mime_type: "audio/mp4; codecs=\"mp4a.40.2\"".to_string(),
                    bitrate: 128_000,
                    sample_rate: Some(44_100),
                    content_length: Some(2_400_000),
                    duration_ms: Some(180_000),
                    loudness_db: Some(-3.8),
                },
                AdaptiveAudioCandidate {
                    itag: 251,
                    url: Some("https://fixture.example/audio.webm?sig=SECRET_OPUS&ip=192.0.2.1".to_string()),
                    signature_cipher: None,
                    mime_type: "audio/webm; codecs=\"opus\"".to_string(),
                    bitrate: 160_000,
                    sample_rate: Some(48_000),
                    content_length: Some(3_000_000),
                    duration_ms: Some(180_000),
                    loudness_db: Some(-4.1),
                },
            ],
        }
    }

    #[test]
    fn resolves_audio_only_opus_candidate_from_sanitized_fixture() {
        let orchestrator = PipelineOrchestrator {
            gate: DefaultGateStage::default(),
            profile_selector: DefaultProfileSelectionStage { min_pack_version: 2 },
            player_requester: FixturePlayerRequester {
                response: Ok(sample_envelope()),
            },
            manifest_parser: DefaultManifestParseStage,
            url_finalizer: DirectUrlOnlyFinalizer,
            handoff: DefaultHandoffStage,
            po_token_provider: NoopPoTokenProvider,
            pack: sample_pack(2, 1_900_000_000, false),
            circuit_breaker: Mutex::new(ProfileCircuitBreaker::new(2, 60)),
        };

        let resolved = orchestrator
            .resolve_with_pack(&base_request(1_800_000_000))
            .expect("fixture should resolve");
        assert_eq!(resolved.codec, "opus");
        assert_eq!(resolved.sample_rate, Some(48_000));
        assert_eq!(resolved.resolver, ResolverKind::OnDeviceInnerTube);
        assert_eq!(resolved.loudness_db, Some(-4.1));
    }

    #[test]
    fn enforces_music_only_policy_and_noop_po_token_fallback() {
        let orchestrator = PipelineOrchestrator {
            gate: DefaultGateStage::default(),
            profile_selector: DefaultProfileSelectionStage { min_pack_version: 2 },
            player_requester: FixturePlayerRequester {
                response: Ok(sample_envelope()),
            },
            manifest_parser: DefaultManifestParseStage,
            url_finalizer: DirectUrlOnlyFinalizer,
            handoff: DefaultHandoffStage,
            po_token_provider: NoopPoTokenProvider,
            pack: sample_pack(2, 1_900_000_000, true),
            circuit_breaker: Mutex::new(ProfileCircuitBreaker::new(2, 60)),
        };

        let mut non_music = base_request(1_800_000_000);
        non_music.is_music_track = false;
        assert!(matches!(
            orchestrator.resolve_with_pack(&non_music),
            Err(ExtractorError::PlayabilityBlocked(_))
        ));

        let err = orchestrator
            .resolve_with_pack(&base_request(1_800_000_000))
            .expect_err("requires_po_token with NoopPoTokenProvider must return PoTokenRequired");
        assert_eq!(err, ExtractorError::PoTokenRequired);
        assert!(err.triggers_server_fallback());
    }

    #[test]
    fn profile_pack_validator_rejects_rollback_and_expiry() {
        let validator = ProfilePackValidator {
            min_accepted_pack_version: 2,
        };
        assert_eq!(
            validator.validate(&sample_pack(1, 1_900_000_000, false), 1_800_000_000),
            Err(ExtractorError::ProfileExpired)
        );
        assert_eq!(
            validator.validate(&sample_pack(2, 1_750_000_000, false), 1_800_000_000),
            Err(ExtractorError::ProfileExpired)
        );
    }

    #[test]
    fn redacts_stream_signatures_tokens_and_cookies() {
        let redacted = redact_stream_url(
            "https://fixture.example/videoplayback?itag=251&sig=ABC&n=XYZ&ip=203.0.113.9&mime=audio/webm",
        );
        assert!(redacted.contains("sig=[REDACTED]"));
        assert!(redacted.contains("n=[REDACTED]"));
        assert!(redacted.contains("ip=[REDACTED]"));
        assert!(redacted.contains("itag=251"));

        let mut headers = BTreeMap::new();
        headers.insert("Cookie".to_string(), "SID=secret".to_string());
        headers.insert("User-Agent".to_string(), "Cadence/1.0".to_string());
        let cleaned = redact_headers(&headers);
        assert_eq!(cleaned.get("Cookie").map(String::as_str), Some("[REDACTED]"));
        assert_eq!(cleaned.get("User-Agent").map(String::as_str), Some("Cadence/1.0"));
    }

    #[test]
    fn pipeline_spec_table_marks_unverified_protocol_items() {
        assert!(PIPELINE_SPEC_TABLE
            .iter()
            .any(|row| row.status == SpecStatus::Verified));
        assert!(PIPELINE_SPEC_TABLE
            .iter()
            .any(|row| row.status == SpecStatus::Unverified));
    }

    #[test]
    fn s0_in_flight_coalesces_concurrent_threads() {
        use std::sync::atomic::{AtomicUsize, Ordering};
        use std::sync::{Arc, Barrier};
        use std::thread;
        use std::time::Duration;

        struct CountingSlowRequester {
            calls: AtomicUsize,
            envelope: PlayerResponseEnvelope,
        }

        impl PlayerRequestStage for CountingSlowRequester {
            fn fetch_player(
                &self,
                _request: &ResolveRequest,
                _profile: &ClientProfile,
                _po_token: Option<&PoToken>,
            ) -> Result<PlayerResponseEnvelope, ExtractorError> {
                self.calls.fetch_add(1, Ordering::SeqCst);
                thread::sleep(Duration::from_millis(40));
                Ok(self.envelope.clone())
            }
        }

        let orchestrator = Arc::new(PipelineOrchestrator {
            gate: DefaultGateStage::default(),
            profile_selector: DefaultProfileSelectionStage { min_pack_version: 2 },
            player_requester: CountingSlowRequester {
                calls: AtomicUsize::new(0),
                envelope: sample_envelope(),
            },
            manifest_parser: DefaultManifestParseStage,
            url_finalizer: DirectUrlOnlyFinalizer,
            handoff: DefaultHandoffStage,
            po_token_provider: NoopPoTokenProvider,
            pack: sample_pack(2, 1_900_000_000, false),
            circuit_breaker: Mutex::new(ProfileCircuitBreaker::new(2, 60)),
        });

        let barrier = Arc::new(Barrier::new(4));
        let mut handles = Vec::new();
        for _ in 0..4 {
            let orch = Arc::clone(&orchestrator);
            let bar = Arc::clone(&barrier);
            handles.push(thread::spawn(move || {
                bar.wait();
                orch.resolve_with_pack(&base_request(1_800_000_000))
            }));
        }

        for h in handles {
            let resolved = h.join().expect("thread join").expect("coalesced resolve");
            assert_eq!(resolved.codec, "opus");
        }
        assert_eq!(orchestrator.player_requester.calls.load(Ordering::SeqCst), 1);
    }

    #[test]
    fn http_401_403_authorization_denied_does_not_fallback_or_retry() {
        use std::sync::atomic::{AtomicUsize, Ordering};

        struct AuthDeniedRequester {
            calls: AtomicUsize,
            status_code: u16,
        }

        impl PlayerRequestStage for AuthDeniedRequester {
            fn fetch_player(
                &self,
                _request: &ResolveRequest,
                _profile: &ClientProfile,
                _po_token: Option<&PoToken>,
            ) -> Result<PlayerResponseEnvelope, ExtractorError> {
                self.calls.fetch_add(1, Ordering::SeqCst);
                Err(ExtractorError::AuthorizationDenied(self.status_code))
            }
        }

        for status in [401u16, 403u16] {
            let mut pack = sample_pack(2, 1_900_000_000, false);
            let mut second_profile = pack.profiles[0].clone();
            second_profile.profile_id = "fixture_profile_2".to_string();
            second_profile.priority = 2;
            pack.profiles.push(second_profile);

            let orchestrator = PipelineOrchestrator {
                gate: DefaultGateStage::default(),
                profile_selector: DefaultProfileSelectionStage { min_pack_version: 2 },
                player_requester: AuthDeniedRequester {
                    calls: AtomicUsize::new(0),
                    status_code: status,
                },
                manifest_parser: DefaultManifestParseStage,
                url_finalizer: DirectUrlOnlyFinalizer,
                handoff: DefaultHandoffStage,
                po_token_provider: NoopPoTokenProvider,
                pack,
                circuit_breaker: Mutex::new(ProfileCircuitBreaker::new(2, 60)),
            };

            let err = orchestrator
                .resolve_with_pack(&base_request(1_800_000_000))
                .expect_err("auth denial must short-circuit");
            assert_eq!(err, ExtractorError::AuthorizationDenied(status));
            assert!(err.is_terminal_policy_block());
            assert!(!err.triggers_profile_fallback());
            assert!(!err.triggers_server_fallback());
            assert_eq!(orchestrator.player_requester.calls.load(Ordering::SeqCst), 1);
        }
    }

    #[test]
    fn validate_https_playback_uri_blocks_ssrf_and_http() {
        let allowed = vec!["fixture.example".to_string()];
        assert!(crate::profile_pack::validate_https_playback_uri(
            "https://cdn.fixture.example/audio.opus",
            &allowed
        )
        .is_ok());

        for bad in [
            "http://cdn.fixture.example/audio.opus",
            "https://127.0.0.1/audio.opus",
            "https://169.254.169.254/latest/meta-data",
            "https://localhost/audio.opus",
            "https://audio.internal/stream.opus",
            "https://user:pass@cdn.fixture.example/audio.opus",
            "https://cdn.fixture.example:8443/audio.opus",
            "https://untrusted.other.example/audio.opus",
        ] {
            assert!(
                matches!(
                    crate::profile_pack::validate_https_playback_uri(bad, &allowed),
                    Err(ExtractorError::InvalidPlaybackHost(_))
                ),
                "expected InvalidPlaybackHost for {bad}"
            );
        }
    }

    #[test]
    fn verify_json_rejects_forbidden_hosts() {
        let mut pack = sample_pack(2, 1_900_000_000, false);
        let validator = ProfilePackValidator {
            min_accepted_pack_version: 2,
        };
        let valid_json = serde_json::to_string(&pack).expect("serialize pack");
        assert!(validator.verify_json(&valid_json, 1_800_000_000).is_ok());

        pack.allowed_playback_hosts = vec!["127.0.0.1".to_string()];
        let bad_json = serde_json::to_string(&pack).expect("serialize bad pack");
        assert!(matches!(
            validator.verify_json(&bad_json, 1_800_000_000),
            Err(ExtractorError::InvalidPlaybackHost(_))
        ));
    }
}
