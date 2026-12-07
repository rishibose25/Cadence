"""End-to-end offline TransitionHints analyzer for PCM buffers and audio files.

Orchestrates:
1. Full-track ITU-R BS.1770-4 integrated LUFS, 4x true peak, and silence trimming
   (streaming in O(1) RAM for files).
2. Local head (~first 30 s) and tail (~last 30 s) rhythm analysis: octave-disambiguated
   BPM + candidates + confidence + DP beats/downbeats.
3. Head/tail RMS energy envelopes, 150 Hz LR4 bass profile, and intro/outro structure.
4. Strict Draft 2020-12 JSON Schema validation prior to returning `TransitionHints`.
"""

from __future__ import annotations

import wave
from dataclasses import dataclass
from pathlib import Path

import numpy as np

from app.analysis.contracts import (
    ANALYSIS_SCHEMA_VERSION,
    AnalysisInfo,
    BeatHints,
    EnergyHints,
    LoudnessHints,
    TempoHints,
    TransitionHints,
    TrimHints,
    validate_transition_hints_dict,
)
from app.analysis.features import (
    analyze_bass_profile,
    classify_intro,
    classify_outro,
    compute_rms_envelope_db,
)
from app.analysis.loudness import (
    DEFAULT_SILENCE_THRESHOLD_DBFS,
    StreamingLoudnessAndTrim,
    compute_integrated_lufs,
    compute_true_peak_dbtp,
    detect_silence_trim,
)
from app.analysis.rhythm import analyze_rhythm_window
from app.analysis.worker import AsyncTransitionAnalyzer

ANALYZER_VERSION = "1.0.0"


@dataclass(frozen=True, slots=True)
class AnalyzerConfig:
    """Configuration for offline crossfade analysis (all deterministic)."""

    head_window_s: float = 30.0
    tail_window_s: float = 30.0
    silence_threshold_dbfs: float = DEFAULT_SILENCE_THRESHOLD_DBFS
    energy_hop_s: float = 0.25
    beats_per_bar: int = 4
    max_downbeats: int = 16
    bpm_min: float = 68.0
    bpm_max: float = 180.0
    bass_crossover_hz: float = 150.0
    use_librosa: bool = False
    prefer_pyloudnorm: bool = True
    validate_schema: bool = True


def _extract_head_tail_slices(
    pcm_2d: np.ndarray,
    sample_rate: int,
    trim: TrimHints,
    config: AnalyzerConfig,
) -> tuple[np.ndarray, float, np.ndarray, float, float]:
    """Slice active head (~30 s) and tail (~30 s) windows after silence trimming."""
    total_frames = pcm_2d.shape[0]
    duration_s = total_frames / float(sample_rate)

    active_start_frame = min(total_frames - 1, max(0, int(round(trim.lead_in_s * sample_rate))))
    active_end_frame = max(
        active_start_frame + 1,
        min(total_frames, total_frames - int(round(trim.lead_out_s * sample_rate))),
    )

    head_len = int(round(config.head_window_s * sample_rate))
    head_end = min(active_end_frame, active_start_frame + head_len)
    head_pcm = pcm_2d[active_start_frame:head_end, :]
    head_start_s = active_start_frame / float(sample_rate)

    tail_len = int(round(config.tail_window_s * sample_rate))
    tail_start = max(active_start_frame, active_end_frame - tail_len)
    tail_pcm = pcm_2d[tail_start:active_end_frame, :]
    tail_start_s = tail_start / float(sample_rate)
    active_end_s = min(duration_s, active_end_frame / float(sample_rate))

    return head_pcm, head_start_s, tail_pcm, tail_start_s, active_end_s


def _build_hints_from_sections(
    *,
    content_id: str,
    sample_rate: int,
    duration_s: float,
    loudness: LoudnessHints,
    trim: TrimHints,
    head_pcm: np.ndarray,
    head_start_s: float,
    tail_pcm: np.ndarray,
    tail_start_s: float,
    active_end_s: float,
    config: AnalyzerConfig,
    gapless_group_id: str | None,
    is_continuous_mix: bool,
) -> TransitionHints:
    head_rhythm = analyze_rhythm_window(
        head_pcm,
        sample_rate,
        head_start_s,
        duration_s,
        beats_per_bar=config.beats_per_bar,
        bpm_min=config.bpm_min,
        bpm_max=config.bpm_max,
        use_librosa=config.use_librosa,
    )
    tail_rhythm = analyze_rhythm_window(
        tail_pcm,
        sample_rate,
        tail_start_s,
        duration_s,
        beats_per_bar=config.beats_per_bar,
        bpm_min=config.bpm_min,
        bpm_max=config.bpm_max,
        use_librosa=config.use_librosa,
    )

    head_rms_db = compute_rms_envelope_db(head_pcm, sample_rate, hop_s=config.energy_hop_s)
    tail_rms_db = compute_rms_envelope_db(tail_pcm, sample_rate, hop_s=config.energy_hop_s)

    max_low_onset = max(head_rhythm.low_band_onset_ratio, tail_rhythm.low_band_onset_ratio)
    bass = analyze_bass_profile(
        head_pcm,
        tail_pcm,
        sample_rate,
        max_low_onset,
        crossover_hz=config.bass_crossover_hz,
    )

    intro = classify_intro(
        head_pcm,
        head_rms_db,
        sample_rate,
        trim.lead_in_s,
        duration_s,
        hop_s=config.energy_hop_s,
    )
    outro = classify_outro(
        tail_pcm,
        tail_rms_db,
        sample_rate,
        tail_start_s,
        active_end_s,
        hop_s=config.energy_hop_s,
    )

    head_downbeats = head_rhythm.downbeats_s[: config.max_downbeats]
    tail_downbeats = (
        tail_rhythm.downbeats_s[-config.max_downbeats :]
        if len(tail_rhythm.downbeats_s) > config.max_downbeats
        else tail_rhythm.downbeats_s
    )

    # Overall confidence blends loudness/trim certainty with head & tail rhythmic confidence.
    rhythm_conf = 0.5 * (head_rhythm.tempo.confidence + tail_rhythm.tempo.confidence)
    overall_conf = float(np.clip(0.30 + 0.70 * rhythm_conf, 0.0, 1.0))

    method = "librosa+bs1770+lr4" if config.use_librosa else "scipy_stft+bs1770+lr4"
    hints = TransitionHints(
        schema_version=ANALYSIS_SCHEMA_VERSION,
        content_id=content_id,
        sample_rate=sample_rate,
        duration_s=duration_s,
        loudness=loudness,
        trim=trim,
        tempo=TempoHints(head=head_rhythm.tempo, tail=tail_rhythm.tempo),
        beats=BeatHints(
            beats_per_bar=config.beats_per_bar,
            head_downbeats_s=head_downbeats,
            tail_downbeats_s=tail_downbeats,
        ),
        energy=EnergyHints(
            hop_s=config.energy_hop_s,
            head_rms_db=head_rms_db,
            tail_rms_db=tail_rms_db,
        ),
        bass=bass,
        intro=intro,
        outro=outro,
        analysis=AnalysisInfo(
            version=ANALYZER_VERSION,
            method=method,
            overall_confidence=overall_conf,
        ),
        gapless_group_id=gapless_group_id,
        is_continuous_mix=is_continuous_mix,
    )

    if config.validate_schema:
        validate_transition_hints_dict(hints.to_dict())
    return hints


def analyze_pcm(
    pcm: np.ndarray,
    sample_rate: int,
    content_id: str,
    *,
    config: AnalyzerConfig | None = None,
    gapless_group_id: str | None = None,
    is_continuous_mix: bool = False,
) -> TransitionHints:
    """Analyze an in-memory PCM buffer of shape `(frames,)` or `(frames, channels)`."""
    cfg = config or AnalyzerConfig()
    if sample_rate < 8000 or sample_rate > 384000:
        raise ValueError(f"sample_rate {sample_rate} outside supported range [8000, 384000]")
    if not content_id:
        raise ValueError("content_id must be non-empty")

    arr = np.asarray(pcm, dtype=np.float64)
    if arr.ndim == 1:
        arr = arr[:, np.newaxis]
    elif arr.ndim != 2:
        raise ValueError(f"Expected 1D or 2D PCM array, got shape {arr.shape}")
    if arr.shape[0] == 0:
        raise ValueError("PCM buffer must contain at least 1 frame")

    duration_s = arr.shape[0] / float(sample_rate)
    lufs = compute_integrated_lufs(arr, sample_rate, prefer_pyloudnorm=cfg.prefer_pyloudnorm)
    true_peak = compute_true_peak_dbtp(arr)
    trim = detect_silence_trim(arr, sample_rate, threshold_dbfs=cfg.silence_threshold_dbfs)

    head_pcm, head_start_s, tail_pcm, tail_start_s, active_end_s = _extract_head_tail_slices(
        arr, sample_rate, trim, cfg
    )

    return _build_hints_from_sections(
        content_id=content_id,
        sample_rate=sample_rate,
        duration_s=duration_s,
        loudness=LoudnessHints(integrated_lufs=lufs, true_peak_dbtp=true_peak),
        trim=trim,
        head_pcm=head_pcm,
        head_start_s=head_start_s,
        tail_pcm=tail_pcm,
        tail_start_s=tail_start_s,
        active_end_s=active_end_s,
        config=cfg,
        gapless_group_id=gapless_group_id,
        is_continuous_mix=is_continuous_mix,
    )


def _read_wav_stdlib(path: Path) -> tuple[np.ndarray, int]:
    """Minimal 16-bit/24-bit/32-bit PCM WAV fallback if `soundfile` is unavailable."""
    with wave.open(str(path), "rb") as wf:
        sample_rate = wf.getframerate()
        channels = wf.getnchannels()
        sampwidth = wf.getsampwidth()
        n_frames = wf.getnframes()
        raw = wf.readframes(n_frames)

    if sampwidth == 2:
        data = np.frombuffer(raw, dtype=np.int16).astype(np.float64) / 32768.0
    elif sampwidth == 4:
        data = np.frombuffer(raw, dtype=np.int32).astype(np.float64) / 2147483648.0
    else:
        raise ValueError(
            f"Unsupported WAV sample width {sampwidth} bytes without `soundfile` installed"
        )
    return data.reshape(-1, channels), sample_rate


def analyze_file(
    path: str | Path,
    content_id: str,
    *,
    config: AnalyzerConfig | None = None,
    gapless_group_id: str | None = None,
    is_continuous_mix: bool = False,
    stream_chunk_s: float = 10.0,
) -> TransitionHints:
    """Stream-analyze an audio file (WAV/FLAC/OGG/OPUS via `soundfile`) in O(1) RAM.

    Pass 1 streams 10 s chunks through BS.1770-4 K-weighting + 4x true-peak + trim.
    Pass 2 seeks directly to the active head (~30 s) and tail (~30 s) windows for rhythm,
    energy, bass, intro, and outro analysis.
    """
    cfg = config or AnalyzerConfig()
    audio_path = Path(path)

    try:
        import soundfile as sf  # type: ignore[import-not-found]
    except ImportError:
        pcm, sr = _read_wav_stdlib(audio_path)
        return analyze_pcm(
            pcm,
            sr,
            content_id,
            config=cfg,
            gapless_group_id=gapless_group_id,
            is_continuous_mix=is_continuous_mix,
        )

    with sf.SoundFile(str(audio_path), mode="r") as f:
        sample_rate = int(f.samplerate)
        channels = int(f.channels)
        total_frames = int(f.frames)
        if total_frames <= 0:
            raise ValueError(f"Audio file {audio_path} has 0 frames")

        acc = StreamingLoudnessAndTrim(
            sample_rate=sample_rate,
            channels=channels,
            threshold_dbfs=cfg.silence_threshold_dbfs,
        )
        chunk_frames = max(4096, int(round(stream_chunk_s * sample_rate)))
        while True:
            block = f.read(frames=chunk_frames, dtype="float64", always_2d=True)
            if block.shape[0] == 0:
                break
            acc.push_chunk(block)

        loudness, trim = acc.finalize()
        duration_s = total_frames / float(sample_rate)

        active_start_frame = min(
            total_frames - 1, max(0, int(round(trim.lead_in_s * sample_rate)))
        )
        active_end_frame = max(
            active_start_frame + 1,
            min(total_frames, total_frames - int(round(trim.lead_out_s * sample_rate))),
        )

        head_len = min(
            active_end_frame - active_start_frame, int(round(cfg.head_window_s * sample_rate))
        )
        f.seek(active_start_frame)
        head_pcm = f.read(frames=head_len, dtype="float64", always_2d=True)
        head_start_s = active_start_frame / float(sample_rate)

        tail_len = min(
            active_end_frame - active_start_frame, int(round(cfg.tail_window_s * sample_rate))
        )
        tail_start_frame = max(active_start_frame, active_end_frame - tail_len)
        f.seek(tail_start_frame)
        tail_pcm = f.read(frames=active_end_frame - tail_start_frame, dtype="float64", always_2d=True)
        tail_start_s = tail_start_frame / float(sample_rate)
        active_end_s = min(duration_s, active_end_frame / float(sample_rate))

    return _build_hints_from_sections(
        content_id=content_id,
        sample_rate=sample_rate,
        duration_s=duration_s,
        loudness=loudness,
        trim=trim,
        head_pcm=head_pcm,
        head_start_s=head_start_s,
        tail_pcm=tail_pcm,
        tail_start_s=tail_start_s,
        active_end_s=active_end_s,
        config=cfg,
        gapless_group_id=gapless_group_id,
        is_continuous_mix=is_continuous_mix,
    )


def create_async_file_analyzer(
    *,
    config: AnalyzerConfig | None = None,
    max_concurrency: int = 2,
    max_cache_entries: int = 512,
) -> AsyncTransitionAnalyzer:
    """Create a production non-blocking `AsyncTransitionAnalyzer` backed by `analyze_file`."""
    cfg = config or AnalyzerConfig()

    def _run(
        path: str | Path,
        content_id: str,
        *,
        gapless_group_id: str | None = None,
        is_continuous_mix: bool = False,
    ) -> TransitionHints:
        return analyze_file(
            path,
            content_id,
            config=cfg,
            gapless_group_id=gapless_group_id,
            is_continuous_mix=is_continuous_mix,
        )

    return AsyncTransitionAnalyzer(
        _run,
        max_concurrency=max_concurrency,
        max_cache_entries=max_cache_entries,
    )
