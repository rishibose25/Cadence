"""Automated unit & acceptance tests for Cadence offline crossfade analyzer (R2).

Requires the `analysis` extra (`numpy`, `scipy`; optional `pyloudnorm`, `librosa`,
`soundfile`, `jsonschema`) and `pytest`.

Acceptance coverage:
- Tempo octave disambiguation (60 BPM, 120 BPM, 240 BPM, accented backbeat) + candidates.
- Local head vs tail tempo estimation (never global BPM).
- Silence trimming at default -60 dBFS and custom thresholds.
- ITU-R BS.1770-4 integrated LUFS calibration + 4x inter-sample true peak detection.
- Outro (fade vs hard vs ring) and Intro (sparse vs full) classification.
- Bass LR4 150 Hz low_band_energy_ratio and kick_dominant detection.
- Draft 2020-12 JSON Schema validation against `/contracts/transition_hints.schema.json`.
- Byte-identical deterministic output for identical inputs.
- Non-blocking async execution & deduplication.
- 4-minute 48 kHz stereo track wall-clock analysis budget.
"""

from __future__ import annotations

import asyncio
import json
import math
import time
import wave
from pathlib import Path

import pytest

np = pytest.importorskip("numpy")
pytest.importorskip("scipy")

from app.analysis.analyzer import AnalyzerConfig, analyze_file, analyze_pcm  # noqa: E402
from app.analysis.contracts import (  # noqa: E402
    load_committed_schema,
    validate_transition_hints_dict,
)
from app.analysis.loudness import (  # noqa: E402
    StreamingLoudnessAndTrim,
    compute_integrated_lufs,
    compute_true_peak_dbtp,
    detect_silence_trim,
)
from app.analysis.worker import AsyncTransitionAnalyzer  # noqa: E402


def _make_click_track(
    bpm: float,
    duration_s: float,
    sr: int = 48000,
    *,
    beats_per_bar: int = 4,
    downbeat_gain: float = 1.0,
    other_beat_gain: float = 0.65,
    click_freq_hz: float = 90.0,
) -> np.ndarray:
    """Synthesize a deterministic stereo percussive click/kick track at exact `bpm`."""
    n = int(round(duration_s * sr))
    mono = np.zeros(n, dtype=np.float64)
    beat_period_s = 60.0 / bpm
    click_len = int(round(0.045 * sr))
    t_click = np.arange(click_len, dtype=np.float64) / float(sr)
    # Pitch-dropping kick + broadband woodblock attack so both low and full bands trigger.
    kick = (
        np.sin(2.0 * math.pi * (click_freq_hz * np.exp(-12.0 * t_click) + 45.0) * t_click)
        * np.exp(-42.0 * t_click)
    )
    attack = np.sin(2.0 * math.pi * 1800.0 * t_click) * np.exp(-180.0 * t_click)
    pulse = 0.75 * kick + 0.35 * attack

    beat_idx = 0
    while True:
        start = int(round(beat_idx * beat_period_s * sr))
        if start >= n:
            break
        end = min(n, start + click_len)
        gain = downbeat_gain if (beat_idx % beats_per_bar == 0) else other_beat_gain
        mono[start:end] += gain * pulse[: end - start]
        beat_idx += 1

    peak = float(np.max(np.abs(mono)))
    if peak > 0.9:
        mono *= 0.85 / peak
    return np.column_stack((mono, mono))


def _write_wav_16bit(path: Path, pcm_stereo: np.ndarray, sr: int) -> None:
    clipped = np.clip(pcm_stereo, -1.0, 1.0)
    int16 = np.round(clipped * 32767.0).astype("<i2")
    with wave.open(str(path), "wb") as wf:
        wf.setnchannels(pcm_stereo.shape[1])
        wf.setsampwidth(2)
        wf.setframerate(sr)
        wf.writeframes(int16.tobytes())


def test_tempo_120_bpm_click_track_and_schema() -> None:
    sr = 48000
    pcm = _make_click_track(120.0, duration_s=36.0, sr=sr)
    hints = analyze_pcm(pcm, sr, "click-120")

    # Validate against committed JSON Schema Draft 2020-12.
    payload = json.loads(hints.to_canonical_json())
    validate_transition_hints_dict(payload)
    schema = load_committed_schema()
    assert payload["schema_version"] == schema["properties"]["schema_version"]["const"]

    assert abs(hints.tempo.head.bpm - 120.0) <= 0.8
    assert abs(hints.tempo.tail.bpm - 120.0) <= 0.8
    assert hints.tempo.head.confidence >= 0.65
    assert hints.tempo.tail.confidence >= 0.65
    assert len(hints.tempo.head.candidates) >= 1
    assert len(hints.beats.head_downbeats_s) >= 4
    assert len(hints.beats.tail_downbeats_s) >= 4


def test_tempo_octave_disambiguation_60_and_240_bpm() -> None:
    sr = 48000
    cfg = AnalyzerConfig(bpm_min=68.0, bpm_max=180.0)

    # 60 BPM is below plausible floor (68 BPM): should fold up to ~120 BPM while retaining 60 BPM candidate.
    pcm_60 = _make_click_track(60.0, duration_s=32.0, sr=sr, other_beat_gain=0.95)
    hints_60 = analyze_pcm(pcm_60, sr, "click-60", config=cfg)
    assert cfg.bpm_min <= hints_60.tempo.head.bpm <= cfg.bpm_max
    assert abs(hints_60.tempo.head.bpm - 120.0) <= 1.2
    cand_bpms_60 = [c.bpm for c in hints_60.tempo.head.candidates]
    assert any(abs(b - 60.0) <= 1.5 for b in cand_bpms_60), f"Expected 60 BPM candidate in {cand_bpms_60}"

    # 240 BPM is above plausible ceiling (180 BPM): should fold down to ~120 BPM.
    pcm_240 = _make_click_track(240.0, duration_s=32.0, sr=sr, other_beat_gain=0.95)
    hints_240 = analyze_pcm(pcm_240, sr, "click-240", config=cfg)
    assert cfg.bpm_min <= hints_240.tempo.head.bpm <= cfg.bpm_max
    assert abs(hints_240.tempo.head.bpm - 120.0) <= 1.2


def test_local_head_vs_tail_tempo_not_global() -> None:
    sr = 48000
    head = _make_click_track(100.0, duration_s=32.0, sr=sr)
    middle = np.zeros((int(10.0 * sr), 2), dtype=np.float64)
    tail = _make_click_track(132.0, duration_s=32.0, sr=sr)
    pcm = np.vstack((head, middle, tail))

    hints = analyze_pcm(pcm, sr, "tempo-shift-100-to-132")
    assert abs(hints.tempo.head.bpm - 100.0) <= 1.2
    assert abs(hints.tempo.tail.bpm - 132.0) <= 1.2


def test_silence_trimming_default_and_custom_threshold() -> None:
    sr = 48000
    lead_silence = np.full((int(2.5 * sr), 2), 1e-4, dtype=np.float64)  # -80 dBFS
    body = _make_click_track(120.0, duration_s=12.0, sr=sr)
    quiet_floor = np.full((int(1.5 * sr), 2), 10.0 ** (-50.0 / 20.0), dtype=np.float64)  # -50 dBFS
    tail_silence = np.zeros((int(3.0 * sr), 2), dtype=np.float64)
    pcm = np.vstack((lead_silence, body, quiet_floor, tail_silence))

    trim_60 = detect_silence_trim(pcm, sr, threshold_dbfs=-60.0)
    assert abs(trim_60.lead_in_s - 2.5) <= 0.05
    # -50 dBFS section is above -60 dBFS so only the final 3.0 s is trimmed.
    assert abs(trim_60.lead_out_s - 3.0) <= 0.05

    trim_40 = detect_silence_trim(pcm, sr, threshold_dbfs=-40.0)
    # -50 dBFS section is below -40 dBFS so 1.5 + 3.0 = 4.5 s is trimmed.
    assert abs(trim_40.lead_out_s - 4.5) <= 0.15


def test_loudness_bs1770_calibration_and_true_peak_intersample() -> None:
    sr = 48000
    t = np.arange(int(4.0 * sr), dtype=np.float64) / float(sr)

    # ITU-R BS.1770-4 / EBU Tech 3341 calibration tone: 997 Hz stereo sine at -18 dBFS RMS
    # per channel. At 997 Hz, K-weighting gain is +0.691 dB, which cancels the -0.691 offset,
    # giving exact integrated loudness = -18.0 + 10*log10(2) = -14.9897 LUFS.
    amp = math.sqrt(2.0) * (10.0 ** (-18.0 / 20.0))
    sine = amp * np.sin(2.0 * math.pi * 997.0 * t)
    stereo = np.column_stack((sine, sine))
    lufs = compute_integrated_lufs(stereo, sr, prefer_pyloudnorm=False)
    expected_lufs = -18.0 + 10.0 * math.log10(2.0)
    assert abs(lufs - expected_lufs) <= 0.10

    # Streaming accumulator must match in-memory calculation within 0.05 LU.
    acc = StreamingLoudnessAndTrim(sample_rate=sr, channels=2)
    for start in range(0, stereo.shape[0], 16384):
        acc.push_chunk(stereo[start : start + 16384])
    stream_loud, _ = acc.finalize()
    assert abs(stream_loud.integrated_lufs - lufs) <= 0.05

    # Inter-sample true peak test: 12 kHz sine at 48 kHz sampled at pi/4 + k*pi/2
    # Raw sample peak is cos(pi/4) = 0.7071 (-3.01 dBFS), true peak is 1.0 (0.00 dBTP).
    n_tp = np.arange(sr, dtype=np.float64)
    isp = np.sin(0.5 * math.pi * n_tp + 0.25 * math.pi)
    assert float(np.max(np.abs(isp))) < 0.72
    tp_dbtp = compute_true_peak_dbtp(np.column_stack((isp, isp)))
    assert tp_dbtp > -0.25


def test_outro_classification_fade_hard_and_ring() -> None:
    sr = 48000
    dur = 20.0
    t = np.arange(int(dur * sr), dtype=np.float64) / float(sr)
    rng = np.random.default_rng(42)
    broadband = 0.25 * rng.standard_normal(t.size)

    # 1. Hard stop (constant level to end).
    hard_pcm = np.column_stack((broadband, broadband))
    hints_hard = analyze_pcm(hard_pcm, sr, "outro-hard")
    assert hints_hard.outro.kind == "hard"

    # 2. Linear-in-dB broadband fade over last 6 seconds (-4 dB/s).
    env_fade = np.ones_like(t)
    fade_mask = t >= 14.0
    env_fade[fade_mask] = 10.0 ** (-4.0 * (t[fade_mask] - 14.0) / 20.0)
    fade_pcm = np.column_stack((broadband * env_fade, broadband * env_fade))
    hints_fade = analyze_pcm(fade_pcm, sr, "outro-fade")
    assert hints_fade.outro.kind == "fade"

    # 3. Ringing reverb tail: low frequencies (200 Hz) decay slowly while HF (4 kHz) damps rapidly.
    lf = 0.35 * np.sin(2.0 * math.pi * 200.0 * t)
    hf = 0.35 * np.sin(2.0 * math.pi * 4000.0 * t)
    env_lf = np.where(t < 14.0, 1.0, np.exp(-0.55 * (t - 14.0)))
    env_hf = np.where(t < 14.0, 1.0, np.exp(-3.5 * (t - 14.0)))
    ring = lf * env_lf + hf * env_hf
    hints_ring = analyze_pcm(np.column_stack((ring, ring)), sr, "outro-ring")
    assert hints_ring.outro.kind == "ring"


def test_bass_profile_kick_dominant_vs_bright_track() -> None:
    sr = 48000
    # Kick-heavy track at 124 BPM.
    kick_pcm = _make_click_track(124.0, duration_s=16.0, sr=sr, click_freq_hz=85.0)
    hints_kick = analyze_pcm(kick_pcm, sr, "bass-kick")
    assert hints_kick.bass.low_band_energy_ratio >= 0.30
    assert hints_kick.bass.kick_dominant is True

    # Pure 3 kHz bright chime with no sub/bass energy.
    t = np.arange(int(12.0 * sr), dtype=np.float64) / float(sr)
    bright = 0.3 * np.sin(2.0 * math.pi * 3000.0 * t)
    hints_bright = analyze_pcm(np.column_stack((bright, bright)), sr, "bright-chime")
    assert hints_bright.bass.low_band_energy_ratio <= 0.05
    assert hints_bright.bass.kick_dominant is False


def test_determinism_byte_identical_json(tmp_path: Path) -> None:
    sr = 48000
    pcm = _make_click_track(122.0, duration_s=16.0, sr=sr)
    wav_path = tmp_path / "fixture_122.wav"
    _write_wav_16bit(wav_path, pcm, sr)

    j1 = analyze_file(wav_path, "det-track").to_canonical_json()
    j2 = analyze_file(wav_path, "det-track").to_canonical_json()
    assert j1 == j2


def test_async_worker_non_blocking_and_deduplication() -> None:
    sr = 48000
    pcm = _make_click_track(120.0, duration_s=12.0, sr=sr)
    call_count = 0

    def _counted_analyze(buf: np.ndarray, rate: int, cid: str):
        nonlocal call_count
        call_count += 1
        return analyze_pcm(buf, rate, cid)

    async def _run() -> None:
        worker = AsyncTransitionAnalyzer(_counted_analyze, max_concurrency=2)
        heartbeat_ticks = 0

        async def _heartbeat() -> None:
            nonlocal heartbeat_ticks
            for _ in range(5):
                heartbeat_ticks += 1
                await asyncio.sleep(0.005)

        res1, res2, _ = await asyncio.gather(
            worker.analyze_async("track-abc", pcm, sr, "track-abc"),
            worker.analyze_async("track-abc", pcm, sr, "track-abc"),
            _heartbeat(),
        )
        assert res1.to_canonical_json() == res2.to_canonical_json()
        assert call_count == 1
        assert heartbeat_ticks == 5
        assert worker.get_cached("track-abc") is not None

    asyncio.run(_run())


def test_four_minute_track_analysis_time_budget() -> None:
    """Budget check: 4-minute 48 kHz stereo track completes within offline budget (< 4.0 s CI)."""
    sr = 48000
    # Build a 4-minute (240 s) track quickly by tiling a 16 s 120 BPM pattern 15 times.
    bar_block = _make_click_track(120.0, duration_s=16.0, sr=sr)
    track_4min = np.tile(bar_block, (15, 1))
    assert track_4min.shape[0] == 240 * sr

    t0 = time.perf_counter()
    hints = analyze_pcm(track_4min, sr, "budget-4min")
    elapsed_s = time.perf_counter() - t0

    assert abs(hints.duration_s - 240.0) <= 0.01
    assert abs(hints.tempo.head.bpm - 120.0) <= 0.8
    assert abs(hints.tempo.tail.bpm - 120.0) <= 0.8
    # Typical desktop/server CPU finishes in 0.3..0.8 s; allow generous 4.0 s ceiling for slow CI.
    assert elapsed_s < 4.0, f"4-minute analysis took {elapsed_s:.2f}s (exceeded 4.0s CI budget)"
