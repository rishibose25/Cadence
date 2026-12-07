"""Zero-dependency stdlib unittest suite for TransitionHints contracts & AsyncTransitionAnalyzer.

Runs in minimal Python 3.11+ environments (including this build container) without
requiring numpy/scipy/pytest, verifying schema alignment with
`/contracts/transition_hints.schema.json`, canonical determinism, rejection of invalid
payloads, and async worker concurrency/coalescing.
"""

from __future__ import annotations

import asyncio
import json
import time
import unittest

from app.analysis.contracts import (
    ANALYSIS_SCHEMA_VERSION,
    AnalysisInfo,
    BassHints,
    BeatHints,
    EnergyHints,
    IntroHints,
    LoudnessHints,
    OutroHints,
    SchemaValidationError,
    TempoCandidate,
    TempoHints,
    TempoSectionHints,
    TransitionHints,
    TrimHints,
    load_committed_schema,
    validate_transition_hints_dict,
)
from app.analysis.worker import AsyncTransitionAnalyzer


def _sample_hints(content_id: str = "track-001") -> TransitionHints:
    return TransitionHints(
        schema_version=ANALYSIS_SCHEMA_VERSION,
        content_id=content_id,
        sample_rate=48000,
        duration_s=240.0,
        loudness=LoudnessHints(integrated_lufs=-14.25, true_peak_dbtp=-0.85),
        trim=TrimHints(lead_in_s=0.45, lead_out_s=1.2, threshold_dbfs=-60.0),
        tempo=TempoHints(
            head=TempoSectionHints(
                bpm=120.0,
                confidence=0.91,
                candidates=(
                    TempoCandidate(bpm=120.0, confidence=0.91),
                    TempoCandidate(bpm=60.0, confidence=0.42),
                ),
            ),
            tail=TempoSectionHints(
                bpm=120.1,
                confidence=0.88,
                candidates=(TempoCandidate(bpm=120.1, confidence=0.88),),
            ),
        ),
        beats=BeatHints(
            beats_per_bar=4,
            head_downbeats_s=(0.5, 2.5, 4.5, 6.5),
            tail_downbeats_s=(230.5, 232.5, 234.5, 236.5),
        ),
        energy=EnergyHints(
            hop_s=0.25,
            head_rms_db=(-24.0, -18.5, -14.2),
            tail_rms_db=(-14.0, -19.5, -28.0),
        ),
        bass=BassHints(low_band_energy_ratio=0.38, kick_dominant=True),
        intro=IntroHints(end_s=8.0, kind="instrumental"),
        outro=OutroHints(start_s=228.0, kind="fade"),
        analysis=AnalysisInfo(
            version="1.0.0",
            method="scipy_stft+bs1770+lr4",
            overall_confidence=0.92,
        ),
        gapless_group_id=None,
        is_continuous_mix=False,
    )


class TransitionHintsContractTest(unittest.TestCase):
    def test_committed_schema_keys_match_contract(self) -> None:
        schema = load_committed_schema()
        hints = _sample_hints()
        payload = json.loads(hints.to_canonical_json())

        self.assertEqual(set(payload.keys()), set(schema["properties"].keys()))
        self.assertTrue(set(schema["required"]).issubset(payload.keys()))
        self.assertEqual(payload["schema_version"], 1)
        validate_transition_hints_dict(payload)

    def test_canonical_json_is_deterministic_and_normalizes_negative_zero(self) -> None:
        from dataclasses import replace

        h1 = _sample_hints("det-1")
        h2 = replace(
            h1,
            trim=TrimHints(lead_in_s=-0.0, lead_out_s=1.2, threshold_dbfs=-60.0),
        )
        j1 = h1.to_canonical_json()
        j2 = _sample_hints("det-1").to_canonical_json()
        self.assertEqual(j1, j2)
        self.assertNotIn("-0.0", h2.to_canonical_json())

    def test_validator_rejects_bad_schema_version_and_extra_fields(self) -> None:
        payload = _sample_hints().to_dict()
        payload["schema_version"] = 2
        with self.assertRaises(SchemaValidationError):
            validate_transition_hints_dict(payload)

        payload2 = _sample_hints().to_dict()
        payload2["unexpected_field"] = True
        with self.assertRaises(SchemaValidationError):
            validate_transition_hints_dict(payload2)

    def test_validator_rejects_invalid_ranges_and_unsorted_downbeats(self) -> None:
        payload = _sample_hints().to_dict()
        payload["beats"]["head_downbeats_s"] = [4.0, 2.0]
        with self.assertRaises(SchemaValidationError):
            validate_transition_hints_dict(payload)

        payload2 = _sample_hints().to_dict()
        payload2["trim"]["lead_in_s"] = 200.0
        payload2["trim"]["lead_out_s"] = 100.0
        with self.assertRaises(SchemaValidationError):
            validate_transition_hints_dict(payload2)

        payload3 = _sample_hints().to_dict()
        payload3["outro"]["kind"] = "abrupt"
        with self.assertRaises(SchemaValidationError):
            validate_transition_hints_dict(payload3)

    def test_async_worker_coalesces_inflight_and_caches(self) -> None:
        calls = 0

        def _slow_stub(cid: str) -> TransitionHints:
            nonlocal calls
            calls += 1
            time.sleep(0.03)
            return _sample_hints(cid)

        async def _scenario() -> None:
            worker = AsyncTransitionAnalyzer(_slow_stub, max_concurrency=2, max_cache_entries=2)
            r1, r2 = await asyncio.gather(
                worker.analyze_async("k1", "k1"),
                worker.analyze_async("k1", "k1"),
            )
            self.assertEqual(calls, 1)
            self.assertEqual(r1.content_id, "k1")
            self.assertEqual(r2.content_id, "k1")

            # Cached hit should not re-invoke analyzer.
            r3 = await worker.analyze_async("k1", "k1")
            self.assertEqual(calls, 1)
            self.assertEqual(r3.content_id, "k1")

            # LRU eviction check (max_cache_entries=2).
            await worker.analyze_async("k2", "k2")
            await worker.analyze_async("k3", "k3")
            self.assertEqual(worker.cache_size, 2)
            self.assertIsNone(worker.get_cached("k1"))
            self.assertIsNotNone(worker.get_cached("k2"))
            self.assertIsNotNone(worker.get_cached("k3"))

        asyncio.run(_scenario())


if __name__ == "__main__":
    unittest.main()
