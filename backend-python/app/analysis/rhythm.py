"""Local head/tail tempo estimation, octave disambiguation, and downbeat tracking.

Design (Requirement R2):
- Operates ONLY on local head (~first 30 s) and tail (~last 30 s) slices, never global BPM,
  so tempo drifts or rubato intros/outros reflect the actual mix regions.
- Downmixes to mono and resamples to 22,050 Hz for fast deterministic STFT onset strength.
- Handles half/double-tempo ambiguity via harmonic comb salience + log-normal metrical
  prior within a plausible range (default 68..=180 BPM), returning structured octave
  candidates and an honest confidence score in [0, 1].
- Tracks beat positions via dynamic programming (Ellis 2007 objective) and selects bar
  downbeat phase via low-band (<150 Hz) onset accent + spectral novelty.
"""

from __future__ import annotations

import math
from dataclasses import dataclass

import numpy as np
from scipy import signal

from app.analysis.contracts import TempoCandidate, TempoSectionHints

ANALYSIS_SR = 22050
STFT_NFFT = 1024
STFT_HOP = 256
# Raw search bounds include sub-harmonics and double-time so octave families are visible.
RAW_BPM_MIN = 34.0
RAW_BPM_MAX = 300.0


@dataclass(frozen=True, slots=True)
class RhythmSectionResult:
    tempo: TempoSectionHints
    beats_s: tuple[float, ...]
    downbeats_s: tuple[float, ...]
    low_band_onset_ratio: float


def _to_mono_22k(pcm: np.ndarray, sample_rate: int) -> tuple[np.ndarray, int]:
    """Mix down to mono float64 and resample deterministically to ~22,050 Hz."""
    arr = np.asarray(pcm, dtype=np.float64)
    mono = arr if arr.ndim == 1 else np.mean(arr, axis=1)
    if not np.all(np.isfinite(mono)):
        mono = np.nan_to_num(mono, nan=0.0, posinf=0.0, neginf=0.0)
    if sample_rate == ANALYSIS_SR:
        return mono, ANALYSIS_SR
    gcd = math.gcd(ANALYSIS_SR, sample_rate)
    up = ANALYSIS_SR // gcd
    down = sample_rate // gcd
    # Cap polyphase ratio for unusual sample rates to keep FIR length tiny.
    if up > 256 or down > 256:
        target_len = max(1, int(round(mono.size * ANALYSIS_SR / float(sample_rate))))
        resampled = signal.resample(mono, target_len)
        return np.asarray(resampled, dtype=np.float64), ANALYSIS_SR
    resampled = signal.resample_poly(mono, up=up, down=down)
    return np.asarray(resampled, dtype=np.float64), ANALYSIS_SR


def compute_onset_envelope(
    mono_22k: np.ndarray,
    sr: int = ANALYSIS_SR,
    *,
    use_librosa: bool = False,
) -> tuple[np.ndarray, np.ndarray, float]:
    """Compute full-band and low-band (<150 Hz) onset strength envelopes.

    Returns `(onset_env, low_onset_env, env_sr_hz)`.
    When `use_librosa=True` and `librosa` (ISC) is installed, uses
    `librosa.onset.onset_strength` for full-band onsets; otherwise uses deterministic
    SciPy STFT log-magnitude positive spectral flux across 40 log-spaced bands.
    """
    env_sr = float(sr) / float(STFT_HOP)
    if mono_22k.size < STFT_NFFT:
        return np.zeros(1, dtype=np.float64), np.zeros(1, dtype=np.float64), env_sr

    # Compute STFT once; used for both low-band downbeat accents and (default) full-band flux.
    freqs, _, zxx = signal.stft(
        mono_22k,
        fs=sr,
        window="hann",
        nperseg=STFT_NFFT,
        noverlap=STFT_NFFT - STFT_HOP,
        boundary="zeros",
        padded=True,
    )
    mag = np.abs(zxx)
    log_mag = np.log1p(10.0 * mag)
    pos_diff = np.maximum(0.0, np.diff(log_mag, axis=1, prepend=log_mag[:, :1]))

    # Low-band (<150 Hz) onset envelope for downbeat & kick accent detection.
    low_mask = (freqs >= 30.0) & (freqs <= 160.0)
    if np.any(low_mask):
        low_env = np.mean(pos_diff[low_mask, :], axis=0)
    else:
        low_env = np.zeros(pos_diff.shape[1], dtype=np.float64)

    full_env: np.ndarray | None = None
    if use_librosa:
        try:
            import librosa  # type: ignore[import-not-found]

            lib_env = librosa.onset.onset_strength(
                y=mono_22k.astype(np.float32, copy=False),
                sr=sr,
                hop_length=STFT_HOP,
                n_fft=STFT_NFFT,
            )
            full_env = np.asarray(lib_env, dtype=np.float64)
            # Align low_env length to librosa envelope length if boundary differs by 1-2 frames.
            min_len = min(full_env.size, low_env.size)
            full_env = full_env[:min_len]
            low_env = low_env[:min_len]
        except Exception:
            full_env = None

    if full_env is None:
        # 40 log-spaced perceptual bands from 30 Hz to 8 kHz (approximates mel weighting
        # without requiring librosa/numba cold-start).
        band_edges = np.geomspace(30.0, min(8000.0, 0.45 * sr), num=41)
        band_flux = np.zeros((40, pos_diff.shape[1]), dtype=np.float64)
        for idx in range(40):
            mask = (freqs >= band_edges[idx]) & (freqs <= band_edges[idx + 1])
            if np.any(mask):
                band_flux[idx] = np.mean(pos_diff[mask, :], axis=0)
        full_env = np.mean(band_flux, axis=0)

    # Adaptive local baseline removal (subtract local 0.5 s median / moving floor)
    # so steady harmonic drones yield near-zero onset strength while transients stand out.
    win = max(5, int(round(0.5 * env_sr)) | 1)
    if full_env.size >= win:
        baseline = signal.medfilt(full_env, kernel_size=win)
        full_env = np.maximum(0.0, full_env - baseline)
        low_base = signal.medfilt(low_env, kernel_size=win)
        low_env = np.maximum(0.0, low_env - low_base)

    return full_env, low_env, env_sr


def _tempo_prior(bpm: float, center_bpm: float = 120.0, sigma_octaves: float = 0.38) -> float:
    """Log-normal metrical preference prior peaking at 120 BPM (Ellis 2007)."""
    if bpm <= 0.0:
        return 0.0
    z = math.log2(bpm / center_bpm) / sigma_octaves
    return math.exp(-0.5 * z * z)


def _parabolic_peak(arr: np.ndarray, idx: int) -> tuple[float, float]:
    """Quadratic interpolation around integer peak index for sub-frame lag precision."""
    if idx <= 0 or idx >= arr.size - 1:
        return float(idx), float(arr[idx])
    y_m = float(arr[idx - 1])
    y_0 = float(arr[idx])
    y_p = float(arr[idx + 1])
    denom = y_m - 2.0 * y_0 + y_p
    if abs(denom) < 1e-12:
        return float(idx), y_0
    delta = 0.5 * (y_m - y_p) / denom
    delta = max(-0.5, min(0.5, delta))
    y_peak = y_0 - 0.25 * (y_m - y_p) * delta
    return float(idx) + delta, y_peak


def _autocorr_normalized(env: np.ndarray, max_lag: int) -> np.ndarray:
    """FFT-accelerated unbiased autocorrelation normalized to R(0) = 1.0."""
    n = env.size
    if n < 8:
        return np.zeros(max_lag + 1, dtype=np.float64)
    x = env - float(np.mean(env))
    energy = float(np.dot(x, x))
    if energy <= 1e-12:
        return np.zeros(max_lag + 1, dtype=np.float64)

    fft_len = 1 << (2 * n - 1).bit_length()
    spec = np.fft.rfft(x, n=fft_len)
    acf = np.fft.irfft(spec * np.conj(spec), n=fft_len)[: max_lag + 1]

    # Mild unbiased overlap compensation capped to avoid high-lag noise blowup.
    lags = np.arange(max_lag + 1, dtype=np.float64)
    overlap_weight = np.maximum(0.35, (n - lags) / float(n))
    acf = acf / (energy * overlap_weight)
    return np.clip(acf, -1.0, 1.0)


def _eval_acf(acf: np.ndarray, lag_f: float) -> float:
    """Linearly interpolate autocorrelation at fractional lag."""
    if lag_f < 1.0 or lag_f >= acf.size - 1:
        return 0.0
    i0 = int(math.floor(lag_f))
    frac = lag_f - i0
    return float(acf[i0] * (1.0 - frac) + acf[i0 + 1] * frac)


def _pulse_coherence(env: np.ndarray, period_frames: float) -> float:
    """Measure phase-locked pulse train contrast at `period_frames` in [0, 1]."""
    if period_frames < 2.0 or env.size < int(2 * period_frames):
        return 0.0
    # Fold envelope modulo period into 16 phase bins.
    n_bins = 16
    indices = np.arange(env.size, dtype=np.float64)
    phase_bins = np.floor(((indices % period_frames) / period_frames) * n_bins).astype(np.int64)
    phase_bins = np.clip(phase_bins, 0, n_bins - 1)
    bin_means = np.zeros(n_bins, dtype=np.float64)
    for b in range(n_bins):
        sel = env[phase_bins == b]
        if sel.size > 0:
            bin_means[b] = float(np.mean(sel))
    total = float(np.sum(bin_means))
    if total <= 1e-12:
        return 0.0
    # Concentration of top 3 adjacent phase bins vs uniform (3/16 = 0.1875).
    ext = np.concatenate((bin_means, bin_means[:2]))
    best_3 = max(float(np.sum(ext[i : i + 3])) for i in range(n_bins))
    concentration = best_3 / total
    return float(np.clip((concentration - 0.22) / 0.65, 0.0, 1.0))


def estimate_local_tempo(
    onset_env: np.ndarray,
    env_sr: float,
    *,
    bpm_min: float = 68.0,
    bpm_max: float = 180.0,
    max_candidates: int = 4,
) -> TempoSectionHints:
    """Estimate local BPM, octave candidates, and confidence from an onset envelope."""
    if onset_env.size < int(2.5 * env_sr) or float(np.max(onset_env)) <= 1e-7:
        return TempoSectionHints(bpm=0.0, confidence=0.0, candidates=())

    # Reject flat noise / steady tones with low onset peak-to-mean crest factor.
    mean_env = float(np.mean(onset_env))
    std_env = float(np.std(onset_env))
    if mean_env <= 1e-9 or std_env / (mean_env + 1e-12) < 0.45:
        return TempoSectionHints(bpm=0.0, confidence=0.0, candidates=())

    min_lag = max(2, int(math.floor(60.0 * env_sr / RAW_BPM_MAX)))
    max_lag = min(onset_env.size // 2, int(math.ceil(60.0 * env_sr / RAW_BPM_MIN)))
    if max_lag <= min_lag + 2:
        return TempoSectionHints(bpm=0.0, confidence=0.0, candidates=())

    acf = _autocorr_normalized(onset_env, max_lag)
    # Build harmonic comb salience over raw lag range [min_lag, max_lag].
    salience = np.zeros(max_lag + 1, dtype=np.float64)
    for lag in range(min_lag, max_lag + 1):
        r1 = max(0.0, float(acf[lag]))
        r2 = max(0.0, _eval_acf(acf, 2.0 * lag))
        r3 = max(0.0, _eval_acf(acf, 3.0 * lag))
        rh = max(0.0, _eval_acf(acf, 0.5 * lag))
        # Direct autocorrelation r1 must be present so pure sub-harmonics don't invent
        # nonexistent double-time peaks before explicit octave disambiguation.
        salience[lag] = r1 * (1.0 + 0.45 * r2 + 0.20 * r3 + 0.25 * rh)

    search_slice = salience[min_lag : max_lag + 1]
    peak_offset = int(np.argmax(search_slice))
    raw_peak_lag = min_lag + peak_offset
    if salience[raw_peak_lag] <= 1e-6:
        return TempoSectionHints(bpm=0.0, confidence=0.0, candidates=())

    # Find distinct local peaks in raw salience.
    local_peaks, _ = signal.find_peaks(search_slice, distance=max(2, int(round(0.08 * env_sr))))
    peak_lags = [min_lag + int(p) for p in local_peaks]
    if raw_peak_lag not in peak_lags:
        peak_lags.append(raw_peak_lag)

    # Evaluate raw peaks + their octave families {0.5x, 1x, 2x}.
    candidate_pool: list[tuple[float, float, float, bool]] = []
    # Tuple: (bpm, weighted_score, raw_confidence, in_plausible_range)
    median_sal = float(np.median(search_slice))
    max_sal = float(salience[raw_peak_lag])

    def _score_bpm(bpm_val: float, folded_from_raw: bool = False) -> tuple[float, float]:
        lag_f = 60.0 * env_sr / bpm_val
        r_direct = max(0.0, _eval_acf(acf, lag_f))
        r_double_lag = max(0.0, _eval_acf(acf, 2.0 * lag_f))
        r_half_lag = max(0.0, _eval_acf(acf, 0.5 * lag_f))
        coherence = _pulse_coherence(onset_env, lag_f)
        prior = _tempo_prior(bpm_val)

        # If a slow fundamental (<bpm_min) is folded up by 2x, r_double_lag carries the
        # pulse strength while r_direct is near zero; discount confidence slightly to signal
        # octave folding to the planner.
        effective_r = max(r_direct, 0.72 * r_double_lag) if folded_from_raw else r_direct
        sal_norm = effective_r * (1.0 + 0.4 * r_double_lag + 0.2 * r_half_lag)
        in_range_bonus = 1.0 if (bpm_min <= bpm_val <= bpm_max) else 0.42
        weighted = sal_norm * (0.35 + 0.65 * prior) * in_range_bonus

        prominence = max(0.0, (max_sal - median_sal) / (max_sal + 1e-9))
        conf = float(
            np.clip(
                (0.55 * min(1.0, effective_r / 0.80) + 0.45 * coherence)
                * (0.4 + 0.6 * prominence),
                0.0,
                1.0,
            )
        )
        if folded_from_raw and r_direct < 0.25:
            conf *= 0.82
        return weighted, conf

    # Seed from top 5 raw salience peaks.
    peak_lags.sort(key=lambda lg: float(salience[lg]), reverse=True)
    for lg in peak_lags[:5]:
        exact_lag, _ = _parabolic_peak(acf, lg)
        if exact_lag <= 1.0:
            continue
        raw_bpm = 60.0 * env_sr / exact_lag
        if not (RAW_BPM_MIN <= raw_bpm <= RAW_BPM_MAX):
            continue

        # Always evaluate raw peak itself.
        w_raw, c_raw = _score_bpm(raw_bpm, folded_from_raw=False)
        candidate_pool.append((raw_bpm, w_raw, c_raw, bpm_min <= raw_bpm <= bpm_max))

        # Explicitly evaluate half-time and double-time octave siblings.
        for mult in (0.5, 2.0):
            oct_bpm = raw_bpm * mult
            if RAW_BPM_MIN <= oct_bpm <= RAW_BPM_MAX:
                is_fold = (raw_bpm < bpm_min and mult == 2.0) or (
                    raw_bpm > bpm_max and mult == 0.5
                )
                w_oct, c_oct = _score_bpm(oct_bpm, folded_from_raw=is_fold)
                # Prefer folding out-of-range raw fundamentals cleanly into [bpm_min, bpm_max].
                if is_fold and (bpm_min <= oct_bpm <= bpm_max):
                    w_oct = max(w_oct, w_raw * 1.15)
                candidate_pool.append((oct_bpm, w_oct, c_oct, bpm_min <= oct_bpm <= bpm_max))

    if not candidate_pool:
        return TempoSectionHints(bpm=0.0, confidence=0.0, candidates=())

    # Deduplicate candidates within ±2.0% BPM, keeping highest weighted score.
    candidate_pool.sort(key=lambda item: item[1], reverse=True)
    deduped: list[tuple[float, float, float, bool]] = []
    for cand in candidate_pool:
        if all(abs(cand[0] - existing[0]) / max(existing[0], 1.0) > 0.02 for existing in deduped):
            deduped.append(cand)

    # Primary tempo MUST prefer plausible [bpm_min, bpm_max] candidates when viable.
    in_range = [c for c in deduped if c[3]]
    best = in_range[0] if in_range else deduped[0]
    best_bpm, _, best_conf, _ = best

    # Keep top candidates (both in-range winner and informative octave alternatives).
    ordered_cands: list[TempoCandidate] = [TempoCandidate(bpm=best_bpm, confidence=best_conf)]
    for cand_bpm, _, cand_conf, _ in deduped:
        if abs(cand_bpm - best_bpm) / max(best_bpm, 1.0) <= 0.02:
            continue
        if cand_conf >= 0.15:
            ordered_cands.append(TempoCandidate(bpm=cand_bpm, confidence=cand_conf))
        if len(ordered_cands) >= max_candidates:
            break

    return TempoSectionHints(
        bpm=best_bpm,
        confidence=best_conf,
        candidates=tuple(ordered_cands),
    )


def track_beats_dp(
    onset_env: np.ndarray,
    env_sr: float,
    bpm: float,
    *,
    tightness: float = 100.0,
) -> np.ndarray:
    """Dynamic-programming beat tracker (Ellis 2007 objective) anchored at `bpm`.

    Returns beat indices in onset-envelope frame units.
    """
    n = onset_env.size
    if bpm <= 0.0 or n < 4:
        return np.empty(0, dtype=np.int64)

    period = 60.0 * env_sr / bpm
    if period < 2.0 or period >= n:
        return np.empty(0, dtype=np.int64)

    # Smooth onset envelope slightly (~20 ms Gaussian) so beat snapping tolerates micro-timing.
    max_env = float(np.max(onset_env))
    if max_env <= 1e-12:
        return np.empty(0, dtype=np.int64)
    local_score = onset_env / max_env

    # Search predecessor window [0.5 * period, 2.0 * period].
    min_step = max(1, int(round(0.5 * period)))
    max_step = max(min_step + 1, int(round(2.0 * period)))
    steps = np.arange(min_step, max_step + 1, dtype=np.float64)
    # Quadratic log-period deviation penalty: -tightness * (log(step / period))^2
    penalties = -tightness * (np.log(steps / period) ** 2)

    cum_score = np.empty(n, dtype=np.float64)
    backlink = np.full(n, -1, dtype=np.int64)

    for t in range(n):
        lo = t - max_step
        hi = t - min_step
        if hi < 0:
            cum_score[t] = local_score[t]
            continue
        start_prev = max(0, lo)
        end_prev = hi + 1
        # Map predecessor indices to matching step offsets (from max_step down to min_step).
        step_offset_start = (t - (end_prev - 1)) - min_step
        step_offset_end = (t - start_prev) - min_step + 1
        prev_scores = cum_score[start_prev:end_prev]
        # Reverse penalties so index matches ascending predecessor index.
        pen_slice = penalties[step_offset_start:step_offset_end][::-1]
        total = prev_scores + pen_slice
        best_rel = int(np.argmax(total))
        if total[best_rel] > 0.0:
            cum_score[t] = local_score[t] + float(total[best_rel])
            backlink[t] = start_prev + best_rel
        else:
            cum_score[t] = local_score[t]

    # Pick strongest final beat within the last 1.5 beat periods.
    tail_start = max(0, n - int(round(1.5 * period)))
    curr = tail_start + int(np.argmax(cum_score[tail_start:]))
    beats: list[int] = []
    while curr >= 0:
        beats.append(curr)
        curr = int(backlink[curr])
    beats.reverse()
    return np.array(beats, dtype=np.int64)


def select_downbeats(
    beat_frames: np.ndarray,
    onset_env: np.ndarray,
    low_onset_env: np.ndarray,
    env_sr: float,
    window_start_s: float,
    duration_s: float,
    *,
    beats_per_bar: int = 4,
) -> tuple[tuple[float, ...], tuple[float, ...]]:
    """Choose bar-downbeat phase m in [0, beats_per_bar) maximizing low-band + onset accent."""
    if beat_frames.size == 0:
        return (), ()

    beats_s = tuple(
        min(duration_s, max(0.0, window_start_s + float(b) / env_sr)) for b in beat_frames
    )

    if beat_frames.size < beats_per_bar:
        return beats_s, (beats_s[0],)

    # Combine low-band (<150 Hz kick/bass) accent and full-band onset accent at each beat.
    n = onset_env.size
    low_max = float(np.max(low_onset_env)) + 1e-12
    full_max = float(np.max(onset_env)) + 1e-12
    beat_accent = np.zeros(beat_frames.size, dtype=np.float64)
    for idx, bf in enumerate(beat_frames):
        lo = max(0, int(bf) - 1)
        hi = min(n, int(bf) + 2)
        beat_accent[idx] = 0.65 * float(np.max(low_onset_env[lo:hi])) / low_max + 0.35 * float(
            np.max(onset_env[lo:hi])
        ) / full_max

    phase_scores = [
        float(np.mean(beat_accent[phase::beats_per_bar])) for phase in range(beats_per_bar)
    ]
    best_phase = int(np.argmax(phase_scores))
    downbeats = tuple(beats_s[best_phase::beats_per_bar])
    return beats_s, downbeats


def analyze_rhythm_window(
    pcm_window: np.ndarray,
    sample_rate: int,
    window_start_s: float,
    total_duration_s: float,
    *,
    beats_per_bar: int = 4,
    bpm_min: float = 68.0,
    bpm_max: float = 180.0,
    use_librosa: bool = False,
) -> RhythmSectionResult:
    """Analyze a local head or tail window for tempo, beats, downbeats, and low-onset ratio."""
    mono_22k, sr_22k = _to_mono_22k(pcm_window, sample_rate)
    onset_env, low_onset_env, env_sr = compute_onset_envelope(
        mono_22k, sr_22k, use_librosa=use_librosa
    )

    tempo = estimate_local_tempo(
        onset_env,
        env_sr,
        bpm_min=bpm_min,
        bpm_max=bpm_max,
    )

    if tempo.bpm > 0.0 and tempo.confidence >= 0.15:
        beat_frames = track_beats_dp(onset_env, env_sr, tempo.bpm)
        beats_s, downbeats_s = select_downbeats(
            beat_frames,
            onset_env,
            low_onset_env,
            env_sr,
            window_start_s,
            total_duration_s,
            beats_per_bar=beats_per_bar,
        )
    else:
        beats_s, downbeats_s = (), ()

    # Measure low-band onset prominence (used by bass kick-dominance detector).
    low_med = float(np.median(low_onset_env)) + 1e-9
    low_p95 = float(np.percentile(low_onset_env, 95)) if low_onset_env.size > 0 else 0.0
    low_ratio = low_p95 / low_med if low_p95 > 1e-6 else 0.0

    return RhythmSectionResult(
        tempo=tempo,
        beats_s=beats_s,
        downbeats_s=downbeats_s,
        low_band_onset_ratio=low_ratio,
    )
