"""Energy envelopes, LR4 150 Hz bass profiling, and intro/outro structure classification."""

from __future__ import annotations

import math

import numpy as np
from scipy import signal

from app.analysis.contracts import BassHints, IntroHints, IntroKind, OutroHints, OutroKind

MIN_RMS_DB = -120.0
MAX_RMS_DB = 12.0


def _to_mono_f64(pcm: np.ndarray) -> np.ndarray:
    arr = np.asarray(pcm, dtype=np.float64)
    mono = arr if arr.ndim == 1 else np.mean(arr, axis=1)
    if not np.all(np.isfinite(mono)):
        mono = np.nan_to_num(mono, nan=0.0, posinf=0.0, neginf=0.0)
    return mono


def compute_rms_envelope_db(
    pcm: np.ndarray,
    sample_rate: int,
    *,
    hop_s: float = 0.25,
) -> tuple[float, ...]:
    """Compute RMS energy envelope in dBFS over fixed `hop_s` windows."""
    arr = np.asarray(pcm, dtype=np.float64)
    if arr.ndim == 1:
        arr = arr[:, np.newaxis]
    if not np.all(np.isfinite(arr)):
        arr = np.nan_to_num(arr, nan=0.0, posinf=0.0, neginf=0.0)

    frames = arr.shape[0]
    hop_frames = max(1, int(round(sample_rate * hop_s)))
    if frames == 0:
        return ()

    n_hops = max(1, (frames + hop_frames - 1) // hop_frames)
    out: list[float] = []
    for idx in range(n_hops):
        start = idx * hop_frames
        end = min(frames, start + hop_frames)
        seg = arr[start:end, :]
        mean_sq = float(np.mean(seg * seg))
        if mean_sq <= 1e-12:
            out.append(MIN_RMS_DB)
        else:
            db = 10.0 * math.log10(mean_sq)
            out.append(float(np.clip(db, MIN_RMS_DB, MAX_RMS_DB)))
    return tuple(out)


def analyze_bass_profile(
    head_pcm: np.ndarray,
    tail_pcm: np.ndarray,
    sample_rate: int,
    low_band_onset_ratio: float,
    *,
    crossover_hz: float = 150.0,
) -> BassHints:
    """Split audio with an LR4 (2x cascaded 2nd-order Butterworth) crossover at 150 Hz.

    Matches the Rust R3 crossover cutoff so `low_band_energy_ratio` and `kick_dominant`
    directly inform `select_low_band_policy()` on the playback side.
    """
    mono_head = _to_mono_f64(head_pcm)
    mono_tail = _to_mono_f64(tail_pcm)
    mono = np.concatenate((mono_head, mono_tail))
    if mono.size < 64:
        return BassHints(low_band_energy_ratio=0.0, kick_dominant=False)

    nyq = 0.5 * float(sample_rate)
    norm_fc = max(1e-4, min(0.45, crossover_hz / nyq))

    # Linkwitz-Riley 4th-order = two cascaded 2nd-order Butterworth passes.
    sos_lp = signal.butter(2, norm_fc, btype="lowpass", output="sos")
    sos_hp = signal.butter(2, norm_fc, btype="highpass", output="sos")

    low = signal.sosfilt(sos_lp, signal.sosfilt(sos_lp, mono))
    high = signal.sosfilt(sos_hp, signal.sosfilt(sos_hp, mono))

    e_low = float(np.mean(low * low))
    e_high = float(np.mean(high * high))
    total = e_low + e_high
    ratio = float(np.clip(e_low / total, 0.0, 1.0)) if total > 1e-12 else 0.0

    # Measure impulsive kick transients in 40..140 Hz using 30 ms RMS peak-to-median ratio.
    kick_lo = max(1e-4, 40.0 / nyq)
    kick_hi = min(0.45, 140.0 / nyq)
    if kick_hi > kick_lo:
        sos_kick = signal.butter(2, [kick_lo, kick_hi], btype="bandpass", output="sos")
        kick_sig = signal.sosfilt(sos_kick, mono)
    else:
        kick_sig = low

    win = max(1, int(round(0.030 * sample_rate)))
    n_win = kick_sig.size // win
    if n_win >= 8:
        env = np.sqrt(np.mean(kick_sig[: n_win * win].reshape(n_win, win) ** 2, axis=1))
        med = float(np.median(env)) + 1e-9
        p95 = float(np.percentile(env, 95))
        kick_crest = p95 / med if p95 > 1e-5 else 0.0
    else:
        kick_crest = 0.0

    kick_dominant = bool(
        ratio >= 0.16 and (kick_crest >= 2.6 or low_band_onset_ratio >= 3.2)
    )

    return BassHints(low_band_energy_ratio=ratio, kick_dominant=kick_dominant)


def classify_intro(
    head_pcm: np.ndarray,
    head_rms_db: tuple[float, ...],
    sample_rate: int,
    lead_in_s: float,
    total_duration_s: float,
    *,
    hop_s: float = 0.25,
) -> IntroHints:
    """Locate intro end timestamp and classify intro texture (silence/sparse/vocal/full/instrumental)."""
    if not head_rms_db:
        return IntroHints(end_s=min(total_duration_s, lead_in_s), kind="silence")

    rms = np.array(head_rms_db, dtype=np.float64)
    body_db = float(np.percentile(rms, 80))

    if body_db <= -50.0:
        return IntroHints(end_s=min(total_duration_s, lead_in_s), kind="silence")

    # Intro ends when RMS reaches within 4 dB of the head body level for >= 1.0 s.
    sustain_hops = max(1, int(round(1.0 / hop_s)))
    target_db = body_db - 4.0
    end_hop = 0
    for i in range(rms.size):
        window = rms[i : min(rms.size, i + sustain_hops)]
        if window.size > 0 and float(np.mean(window)) >= target_db:
            end_hop = i
            break
    else:
        end_hop = rms.size

    intro_len_s = end_hop * hop_s
    intro_end_s = min(total_duration_s, max(lead_in_s, lead_in_s + intro_len_s))

    kind: IntroKind
    if lead_in_s >= 4.0 and intro_len_s <= 0.5:
        kind = "silence"
    elif intro_len_s < 1.25:
        kind = "full"
    else:
        intro_slice_db = rms[: max(1, end_hop)]
        intro_mean_db = float(np.mean(intro_slice_db))
        # Inspect spectral distribution of the intro region to distinguish vocal vs sparse/instrumental.
        intro_frames = max(1, min(head_pcm.shape[0], int(round(intro_len_s * sample_rate))))
        mono_intro = _to_mono_f64(head_pcm[:intro_frames])
        vocal_ratio = _vocal_band_energy_ratio(mono_intro, sample_rate)

        if intro_mean_db <= body_db - 9.0:
            kind = "sparse"
        elif vocal_ratio >= 0.62:
            kind = "vocal"
        else:
            kind = "instrumental"

    return IntroHints(end_s=intro_end_s, kind=kind)


def _vocal_band_energy_ratio(mono: np.ndarray, sample_rate: int) -> float:
    """Fraction of spectral energy concentrated in the 300..3400 Hz vocal formant band."""
    if mono.size < 256:
        return 0.0
    n_fft = min(4096, 1 << (mono.size.bit_length() - 1))
    if n_fft < 256:
        return 0.0
    freqs, psd = signal.welch(mono, fs=sample_rate, nperseg=n_fft)
    total = float(np.sum(psd))
    if total <= 1e-18:
        return 0.0
    vocal_mask = (freqs >= 300.0) & (freqs <= 3400.0)
    return float(np.sum(psd[vocal_mask]) / total)


def classify_outro(
    tail_pcm: np.ndarray,
    tail_rms_db: tuple[float, ...],
    sample_rate: int,
    tail_start_s: float,
    active_end_s: float,
    *,
    hop_s: float = 0.25,
) -> OutroHints:
    """Locate outro start timestamp and classify ending as `fade`, `hard`, or `ring`.

    Distinction:
    - `hard`: sustained level right up to `active_end_s` (minimal decay < 1.25 s).
    - `fade`: steady broadband linear-in-dB fader pull (high linear R^2, flat spectral tilt).
    - `ring`: natural reverb / acoustic tail with high-frequency damping (spectral darkening
      during decay, or non-linear exponential decay after last transient).
    """
    if not tail_rms_db:
        return OutroHints(start_s=max(0.0, active_end_s), kind="hard")

    rms = np.array(tail_rms_db, dtype=np.float64)
    body_db = float(np.percentile(rms, 80))

    # Walk backwards from the end of the tail window to find the last full-body hop.
    drop_thresh_db = body_db - 4.0
    last_body_hop = rms.size - 1
    while last_body_hop > 0 and rms[last_body_hop] < drop_thresh_db:
        last_body_hop -= 1

    decay_hops = rms.size - 1 - last_body_hop
    decay_s = decay_hops * hop_s
    outro_start_s = min(active_end_s, max(0.0, tail_start_s + last_body_hop * hop_s))

    kind: OutroKind
    if decay_s < 1.25 or body_db <= -55.0:
        kind = "hard"
    else:
        decay_db = rms[last_body_hop:]
        t = np.arange(decay_db.size, dtype=np.float64) * hop_s
        # Linear regression of dB vs time over the decaying outro segment.
        t_mean = float(np.mean(t))
        y_mean = float(np.mean(decay_db))
        ss_tt = float(np.sum((t - t_mean) ** 2))
        ss_yy = float(np.sum((decay_db - y_mean) ** 2))
        if ss_tt > 1e-9 and ss_yy > 1e-9:
            slope = float(np.sum((t - t_mean) * (decay_db - y_mean)) / ss_tt)
            pred = y_mean + slope * (t - t_mean)
            r2 = 1.0 - float(np.sum((decay_db - pred) ** 2) / ss_yy)
        else:
            slope = 0.0
            r2 = 0.0

        # Check spectral darkening between first half and second half of the outro tail.
        outro_sample_start = int(round(last_body_hop * hop_s * sample_rate))
        mono_outro = _to_mono_f64(tail_pcm[outro_sample_start:])
        darkening_ratio = _hf_darkening_ratio(mono_outro, sample_rate)

        # Broadband linear fade preserves spectral balance (darkening_ratio ~ 1.0);
        # acoustic reverb ring damps HF faster than LF (darkening_ratio < 0.62).
        if darkening_ratio < 0.62:
            kind = "ring"
        elif slope <= -1.0 and r2 >= 0.72:
            kind = "fade"
        elif decay_s >= 1.5:
            kind = "ring"
        else:
            kind = "hard"

    return OutroHints(start_s=outro_start_s, kind=kind)


def _hf_darkening_ratio(mono_outro: np.ndarray, sample_rate: int) -> float:
    """Ratio of HF/LF spectral balance in the late half vs early half of the outro (<0.62 => ring)."""
    if mono_outro.size < 2048:
        return 1.0
    mid = mono_outro.size // 2
    early = mono_outro[:mid]
    late = mono_outro[mid:]

    def _hf_fraction(seg: np.ndarray) -> float:
        n_fft = min(2048, 1 << (seg.size.bit_length() - 1))
        if n_fft < 256:
            return 0.5
        freqs, psd = signal.welch(seg, fs=sample_rate, nperseg=n_fft)
        total = float(np.sum(psd))
        if total <= 1e-18:
            return 0.0
        hf = float(np.sum(psd[freqs >= 1500.0]))
        return hf / total

    hf_early = _hf_fraction(early)
    hf_late = _hf_fraction(late)
    if hf_early <= 0.05:
        # Pure low-frequency signal; cannot prove HF damping.
        return 1.0
    return hf_late / hf_early
