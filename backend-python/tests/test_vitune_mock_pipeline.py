"""Unit test suite for the offline ViTune-style mock source-resolution pipeline.

Tests synthetic client profile fallback, format selection heuristics,
metadata extraction, rate-limit / challenge handling, decoupled media URI
providers, and sensitive log redaction. All tests use synthetic fixtures
and never make live network calls.
"""

import unittest

from app.schemas.mock_pipeline import (
    MockAudioFormat,
    MockClientContext,
    MockPipelineResolution,
    MockPlayabilityStatus,
    MockPlayerResponse,
)
from app.services.mock_pipeline import (
    BackoffCalculator,
    LocalSampleMediaUriProvider,
    MockFixtureRegistry,
    MockPipelineResolver,
    default_synthetic_profiles,
    redact_mock_log,
    select_audio_format,
)


class TestViTuneMockPipeline(unittest.TestCase):
    """Test suite exercising the offline mock pipeline control flow."""

    def setUp(self) -> None:
        self.registry = MockFixtureRegistry()
        self.profiles = [
            MockClientContext(
                client_name="SYNTH_PROFILE_A",
                client_version="1.0.0",
                synthetic_headers={"X-Mock": "ProfileA"},
            ),
            MockClientContext(
                client_name="SYNTH_PROFILE_B",
                client_version="2.0.0",
                synthetic_headers={"X-Mock": "ProfileB"},
            ),
            MockClientContext(
                client_name="SYNTH_PROFILE_C",
                client_version="3.0.0",
                synthetic_headers={"X-Mock": "ProfileC"},
            ),
        ]
        self.uri_provider = LocalSampleMediaUriProvider("cadence://test/mock")
        self.resolver = MockPipelineResolver(
            profiles=self.profiles,
            fixture_registry=self.registry,
            uri_provider=self.uri_provider,
        )

    def test_unavailable_profile_followed_by_playable_mock_response(self) -> None:
        """Test profile fallback: Profile A is unplayable, Profile B succeeds and wins."""
        video_id = "synth_track_001"

        # Profile A: Unplayable (e.g. login required or restricted)
        self.registry.register(
            MockPlayerResponse(
                video_id=video_id,
                client_name="SYNTH_PROFILE_A",
                playability_status=MockPlayabilityStatus.LOGIN_REQUIRED,
                status_reason="Sign-in required on Profile A",
            )
        )

        # Profile B: Playable with valid audio-only format
        self.registry.register(
            MockPlayerResponse(
                video_id=video_id,
                client_name="SYNTH_PROFILE_B",
                playability_status=MockPlayabilityStatus.OK,
                duration_seconds=215,
                formats=[
                    MockAudioFormat(
                        format_id=251,
                        mime_type="audio/webm; codecs=\"opus\"",
                        bitrate_kbps=160,
                        loudness_db=-7.5,
                        duration_seconds=215,
                    )
                ],
            )
        )

        resolution = self.resolver.resolve(video_id=video_id, request_id="req_001")

        self.assertEqual(resolution.playability_status, MockPlayabilityStatus.OK)
        self.assertEqual(resolution.winning_client_name, "SYNTH_PROFILE_B")
        self.assertEqual(
            resolution.profiles_attempted,
            ["SYNTH_PROFILE_A", "SYNTH_PROFILE_B"],
        )
        self.assertIsNotNone(resolution.selected_format)
        self.assertEqual(resolution.selected_format.format_id, 251)
        self.assertEqual(resolution.duration_seconds, 215)
        self.assertEqual(resolution.loudness_db, -7.5)
        self.assertEqual(resolution.playback_uri, "cadence://test/mock/synth_track_001?fmt=251")

    def test_selection_stops_at_first_playable_response_with_usable_audio(self) -> None:
        """Test short-circuiting: Profile A is playable, so Profile B is never attempted."""
        video_id = "synth_track_first_wins"

        self.registry.register(
            MockPlayerResponse(
                video_id=video_id,
                client_name="SYNTH_PROFILE_A",
                playability_status=MockPlayabilityStatus.OK,
                duration_seconds=180,
                formats=[
                    MockAudioFormat(
                        format_id=140,
                        mime_type="audio/mp4; codecs=\"mp4a.40.2\"",
                        bitrate_kbps=128,
                    )
                ],
            )
        )
        self.registry.register(
            MockPlayerResponse(
                video_id=video_id,
                client_name="SYNTH_PROFILE_B",
                playability_status=MockPlayabilityStatus.OK,
                duration_seconds=180,
                formats=[
                    MockAudioFormat(
                        format_id=251,
                        mime_type="audio/webm; codecs=\"opus\"",
                        bitrate_kbps=160,
                    )
                ],
            )
        )

        resolution = self.resolver.resolve(video_id=video_id, request_id="req_002")

        self.assertEqual(resolution.playability_status, MockPlayabilityStatus.OK)
        self.assertEqual(resolution.winning_client_name, "SYNTH_PROFILE_A")
        self.assertEqual(resolution.profiles_attempted, ["SYNTH_PROFILE_A"])
        self.assertEqual(resolution.selected_format.format_id, 140)

    def test_preferred_fixture_formats_and_bitrate_fallback(self) -> None:
        """Test heuristic format prioritization: 251 > 140 > highest audio bitrate."""
        # Case A: Both 251 (Opus) and 140 (AAC) present -> 251 preferred
        formats_a = [
            MockAudioFormat(format_id=140, mime_type="audio/mp4", bitrate_kbps=128),
            MockAudioFormat(format_id=251, mime_type="audio/webm; codecs=\"opus\"", bitrate_kbps=160),
            MockAudioFormat(format_id=250, mime_type="audio/webm; codecs=\"opus\"", bitrate_kbps=70),
        ]
        res_a = select_audio_format(formats_a)
        self.assertEqual(res_a.selected_format.format_id, 251)
        self.assertTrue(res_a.preferred_itag_matched)
        self.assertEqual(res_a.selection_reason, "preferred_format_251_opus")

        # Case B: Only 140 present -> 140 preferred over non-251
        formats_b = [
            MockAudioFormat(format_id=250, mime_type="audio/webm", bitrate_kbps=70),
            MockAudioFormat(format_id=140, mime_type="audio/mp4", bitrate_kbps=128),
        ]
        res_b = select_audio_format(formats_b)
        self.assertEqual(res_b.selected_format.format_id, 140)
        self.assertTrue(res_b.preferred_itag_matched)
        self.assertEqual(res_b.selection_reason, "preferred_format_140_aac")

        # Case C: Neither 251 nor 140 present -> fall back to highest bitrate
        formats_c = [
            MockAudioFormat(format_id=249, mime_type="audio/webm", bitrate_kbps=50),
            MockAudioFormat(format_id=250, mime_type="audio/webm", bitrate_kbps=70),
            MockAudioFormat(format_id=139, mime_type="audio/mp4", bitrate_kbps=48),
        ]
        res_c = select_audio_format(formats_c)
        self.assertEqual(res_c.selected_format.format_id, 250)
        self.assertFalse(res_c.preferred_itag_matched)
        self.assertEqual(res_c.selection_reason, "highest_bitrate_fallback")

        # Case D: Mixed video/audio list -> ignores video formats entirely
        formats_d = [
            MockAudioFormat(
                format_id=137,
                mime_type="video/mp4",
                bitrate_kbps=4000,
                is_audio_only=False,
            ),
            MockAudioFormat(
                format_id=140,
                mime_type="audio/mp4",
                bitrate_kbps=128,
                is_audio_only=True,
            ),
        ]
        res_d = select_audio_format(formats_d)
        self.assertEqual(res_d.selected_format.format_id, 140)
        self.assertTrue(res_d.selected_format.is_usable_audio())

    def test_mime_type_and_metadata_parsing(self) -> None:
        """Test parsing of MIME type, bitrate, loudness, sample rate, and duration."""
        fmt = MockAudioFormat(
            format_id=251,
            mime_type="audio/webm; codecs=\"opus\"",
            bitrate_kbps=160,
            sample_rate_hz=48000,
            loudness_db=-8.2,
            content_length_bytes=4200000,
            is_audio_only=True,
        )
        self.assertTrue(fmt.is_usable_audio())
        self.assertEqual(fmt.sample_rate_hz, 48000)
        self.assertEqual(fmt.loudness_db, -8.2)
        self.assertEqual(fmt.content_length_bytes, 4200000)

        # Video MIME rejected
        video_fmt = MockAudioFormat(
            format_id=18,
            mime_type="video/mp4",
            bitrate_kbps=500,
            is_audio_only=False,
        )
        self.assertFalse(video_fmt.is_usable_audio())

    def test_invalid_identifiers_and_exhausted_profiles(self) -> None:
        """Test invalid IDs and unplayable fallback exhaustion."""
        # Invalid ID characters (e.g. injection attempt)
        bad_res = self.resolver.resolve(video_id="../evil/path", request_id="req_bad")
        self.assertEqual(bad_res.playability_status, MockPlayabilityStatus.UNPLAYABLE)
        self.assertEqual(bad_res.error_code, "invalid_identifier")

        # All profiles unplayable
        video_id = "synth_all_unplayable"
        for profile in self.profiles:
            self.registry.register(
                MockPlayerResponse(
                    video_id=video_id,
                    client_name=profile.client_name,
                    playability_status=MockPlayabilityStatus.UNPLAYABLE,
                    status_reason="Content unplayable on this client",
                )
            )
        exhaust_res = self.resolver.resolve(video_id=video_id, request_id="req_exhaust")
        self.assertEqual(exhaust_res.playability_status, MockPlayabilityStatus.UNPLAYABLE)
        self.assertEqual(len(exhaust_res.profiles_attempted), 3)
        self.assertEqual(exhaust_res.error_code, "all_profiles_unplayable")

    def test_rate_limit_and_retry_after_backoff_handling(self) -> None:
        """Test rate limit detection and bounded backoff with Retry-After header."""
        video_id = "synth_rate_limited"
        self.registry.register(
            MockPlayerResponse(
                video_id=video_id,
                client_name="SYNTH_PROFILE_A",
                playability_status=MockPlayabilityStatus.RATE_LIMITED,
                retry_after_seconds=5,
            )
        )

        res = self.resolver.resolve(video_id=video_id, request_id="req_rl")
        self.assertEqual(res.playability_status, MockPlayabilityStatus.RATE_LIMITED)
        self.assertEqual(res.error_code, "rate_limit_exceeded")
        self.assertEqual(res.retry_after_seconds, 5)

        # Verify BackoffCalculator
        calc = BackoffCalculator(base_delay_ms=100.0, max_delay_ms=1000.0)
        delay = calc.compute_delay_ms(attempt=2, retry_after_seconds=3)
        self.assertEqual(delay, 1000.0)  # Capped at max_delay_ms

    def test_bot_challenge_halts_retries_immediately(self) -> None:
        """Test bot challenge stops further attempts immediately without evasion."""
        video_id = "synth_bot_challenge"
        # Profile A triggers challenge
        self.registry.register(
            MockPlayerResponse(
                video_id=video_id,
                client_name="SYNTH_PROFILE_A",
                playability_status=MockPlayabilityStatus.BOT_CHALLENGE,
                status_reason="Synthetic challenge triggered",
            )
        )
        # Profile B would be OK, but must NEVER be probed when challenge is flagged
        self.registry.register(
            MockPlayerResponse(
                video_id=video_id,
                client_name="SYNTH_PROFILE_B",
                playability_status=MockPlayabilityStatus.OK,
                duration_seconds=120,
                formats=[MockAudioFormat(format_id=251, mime_type="audio/webm", bitrate_kbps=160)],
            )
        )

        res = self.resolver.resolve(video_id=video_id, request_id="req_bot")
        self.assertEqual(res.playability_status, MockPlayabilityStatus.BOT_CHALLENGE)
        self.assertEqual(res.error_code, "bot_challenge_detected")
        self.assertEqual(res.profiles_attempted, ["SYNTH_PROFILE_A"])

    def test_sensitive_credential_and_token_redaction(self) -> None:
        """Test redacting tokens, keys, and signatures in diagnostics log messages."""
        raw_msg = (
            "Resolved stream with Authorization: Bearer secret_mock_token_12345 "
            "url=cadence://mock?token=secret123&sig=sig456&key=key789"
        )
        sanitized = redact_mock_log(raw_msg)
        self.assertNotIn("secret_mock_token_12345", sanitized)
        self.assertNotIn("secret123", sanitized)
        self.assertNotIn("sig456", sanitized)
        self.assertNotIn("key789", sanitized)
        self.assertIn("Bearer [REDACTED]", sanitized)
        self.assertIn("token=[REDACTED]", sanitized)

    def test_expired_resource_and_refresh_flow(self) -> None:
        """Test handling expired playback descriptors and refreshing via documented flow."""
        video_id = "synth_expired_track"
        # Initial response has expired descriptor (e.g. unplayable or expired reason)
        self.registry.register(
            MockPlayerResponse(
                video_id=video_id,
                client_name="SYNTH_PROFILE_A",
                playability_status=MockPlayabilityStatus.UNPLAYABLE,
                status_reason="Descriptor expired; refresh required.",
            )
        )
        first_res = self.resolver.resolve(video_id=video_id, request_id="req_exp_1")
        self.assertEqual(first_res.playability_status, MockPlayabilityStatus.UNPLAYABLE)

        # Refresh provider updates registration with fresh authorized descriptor
        self.registry.register(
            MockPlayerResponse(
                video_id=video_id,
                client_name="SYNTH_PROFILE_A",
                playability_status=MockPlayabilityStatus.OK,
                duration_seconds=200,
                formats=[
                    MockAudioFormat(
                        format_id=251,
                        mime_type="audio/webm; codecs=\"opus\"",
                        bitrate_kbps=160,
                        loudness_db=-6.0,
                    )
                ],
            )
        )
        refreshed_res = self.resolver.resolve(video_id=video_id, request_id="req_exp_2")
        self.assertEqual(refreshed_res.playability_status, MockPlayabilityStatus.OK)
        self.assertEqual(refreshed_res.selected_format.format_id, 251)
        self.assertEqual(refreshed_res.loudness_db, -6.0)

    def test_backend_outage_local_playback_remains_available(self) -> None:
        """Test that local file/sample playback is immediately available even when backend/mock registry is empty."""
        local_uri_provider = LocalSampleMediaUriProvider(scheme_prefix="file:///data/local/music")
        local_track_uri = local_uri_provider.get_media_uri("local_track_001", 16)
        self.assertEqual(local_track_uri, "file:///data/local/music/local_track_001?fmt=16")
        self.assertTrue(local_track_uri.startswith("file:///data/local/music/"))

        # Remote resolution for unknown ID returns typed unplayable without throwing unhandled exceptions
        res = self.resolver.resolve(video_id="unknown_remote_id", request_id="req_offline")
        self.assertEqual(res.playability_status, MockPlayabilityStatus.UNPLAYABLE)

    def test_unsupported_source_metadata_only(self) -> None:
        """Test that YouTube Music source or video formats return typed unsupported state without workarounds."""
        video_id = "ytm:sample_metadata_only"
        # Video with only video streams (no usable audio/ MIME)
        self.registry.register(
            MockPlayerResponse(
                video_id=video_id,
                client_name="SYNTH_PROFILE_A",
                playability_status=MockPlayabilityStatus.OK,
                duration_seconds=300,
                formats=[
                    MockAudioFormat(
                        format_id=137,
                        mime_type="video/mp4",
                        bitrate_kbps=3000,
                        is_audio_only=False,
                    )
                ],
            )
        )
        res = self.resolver.resolve(video_id=video_id, request_id="req_ytm")
        # Since no usable audio format exists, fallback marks all profiles unplayable
        self.assertEqual(res.playability_status, MockPlayabilityStatus.UNPLAYABLE)
        self.assertIsNone(res.selected_format)
        self.assertIsNone(res.playback_uri)


if __name__ == "__main__":
    unittest.main()
