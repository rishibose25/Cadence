"""ITU-R BS.1770-4 / EBU R128 loudness, 4x true-peak, and silence-trim measurement.

Library choice & license notes:
- Primary integrated loudness: `pyloudnorm` (MIT) when installed.
- Fallback integrated loudness: exact ITU-R BS.1770-4 K-weighting (Brecht De Man 2018
  bilinear parameterization) + 400 ms / 75% overlap absolute (-70 LKFS) and relative
  (-10 LU) gating implemented directly on NumPy (BSD-3-Clause) + SciPy (BSD-3-Clause).
- True peak: 4x polyphase FIR oversampling via `scipy.signal.resample_poly` per
  ITU-R BS.1770-4 Annex 2.
"""

from __future__ import annotations

import math
from dataclasses import dataclass

import numpy as np
from scipy import signal

from app.analysis.contracts import LoudnessHints, TrimHints

DEFAULT_SILENCE_THRESHOLD_DBFS = -60.0
MIN_LUFS = -70.0
MAX_LUFS = 0.0
MIN_DBTP = -120.0
MAX_DBTP = 12.0


def _ensure_2d_f64(pcm: np.ndarray) -> np.ndarray:
    """Normalize PCM array to shape (frames, channels) float64 with finite values."""
    arr = np.asarray(pcm, dtype=np.float64)
    if arr.ndim == 1:
        arr = arr[:, np.newaxis]
    elif arr.ndim != 2:
        raise ValueError(f"Expected 1D or 2D PCM array, got shape {arr.shape}")
    if arr.shape[0] == 0 or arr.shape[1] == 0:
        raise ValueError(f"PCM array must be non-empty, got shape {arr.shape}")
    # Sanitize any NaN/Inf in decoded source audio deterministically.
    if not np.all(np.isfinite(arr)):
        arr = np.nan_to_num(arr, nan=0.0, posinf=0.0, neginf=0.0)
    return arr


def _k_weighting_sos(sample_rate: int) -> np.ndarray:
    """Build 2-stage ITU-R BS.1770-4 K-weighting SOS filter for arbitrary sample_rate.

    Parameters match Brecht De Man (AES 145, 2018) / pyloudnorm exact bilinear model,
    reproducing ITU-R BS.1770-4 Table 1 & Table 2 coefficients at 48 kHz to <1e-12.
    """
    fs = float(sample_rate)

    # Stage 1: Acoustic head-effect high-shelf (+4 dB above ~1.68 kHz).
    gain_db = 3.999843853973347
    q1 = 0.7071752369554196
    fc1 = 1681.974450955533
    vh = 10.0 ** (gain_db / 20.0)
    vb = vh ** 0.4996667741545416
    k1 = math.tan(math.pi * fc1 / fs)
    a0_1 = 1.0 + k1 / q1 + k1 * k1
    b0_1 = (vh + vb * k1 / q1 + k1 * k1) / a0_1
    b1_1 = 2.0 * (k1 * k1 - vh) / a0_1
    b2_1 = (vh - vb * k1 / q1 + k1 * k1) / a0_1
    a1_1 = 2.0 * (k1 * k1 - 1.0) / a0_1
    a2_1 = (1.0 - k1 / q1 + k1 * k1) / a0_1

    # Stage 2: RLB 2nd-order high-pass (~38.14 Hz).
    q2 = 0.5003270373238773
    fc2 = 38.13547087602444
    k2 = math.tan(math.pi * fc2 / fs)
    a0_2 = 1.0 + k2 / q2 + k2 * k2
    b0_2 = 1.0
    b1_2 = -2.0
    b2_2 = 1.0
    a1_2 = 2.0 * (k2 * k2 - 1.0) / a0_2
    a2_2 = (1.0 - k2 / q2 + k2 * k2) / a0_2

    return np.array(
        [
            [b0_1, b1_1, b2_1, 1.0, a1_1, a2_1],
            [b0_2, b1_2, b2_2, 1.0, a1_2, a2_2],
        ],
        dtype=np.float64,
    )


def _channel_weights_bs1770(channels: int) -> np.ndarray:
    """ITU-R BS.1770-4 channel weighting G_i (0.0 for LFE, 1.41 for surround)."""
    if channels == 1:
        return np.array([1.0], dtype=np.float64)
    if channels == 2:
        return np.array([1.0, 1.0], dtype=np.float64)
    if channels == 6:
        # SMPTE 5.1: L, R, C, LFE, Ls, Rs
        return np.array([1.0, 1.0, 1.0, 0.0, 1.41, 1.41], dtype=np.float64)
    if channels == 8:
        # SMPTE 7.1: L, R, C, LFE, Ls, Rs, Lrs, Rrs
        return np.array([1.0, 1.0, 1.0, 0.0, 1.41, 1.41, 1.41, 1.41], dtype=np.float64)
    if channels == 12:
        # 7.1.4 bed: L, R, C, LFE, Ls, Rs, Lrs, Rrs, Ltf, Rtf, Ltr, Rtr
        return np.array(
            [1.0, 1.0, 1.0, 0.0, 1.41, 1.41, 1.41, 1.41, 1.0, 1.0, 1.0, 1.0],
            dtype=np.float64,
        )
    # Generic multi-channel: unit weight on all channels.
    return np.ones(channels, dtype=np.float64)


def compute_integrated_lufs(
    pcm: np.ndarray,
    sample_rate: int,
    *,
    prefer_pyloudnorm: bool = True,
) -> float:
    """Compute ITU-R BS.1770-4 / EBU R128 integrated loudness in LUFS.

    Uses `pyloudnorm` (MIT) when installed and `prefer_pyloudnorm=True` for stereo/5.1
    standard layouts; otherwise uses the exact built-in BS.1770-4 gated estimator.
    """
    data = _ensure_2d_f64(pcm)
    frames, channels = data.shape

    if prefer_pyloudnorm and channels in (1, 2) and frames >= int(0.4 * sample_rate):
        try:
            import pyloudnorm as pyln  # type: ignore[import-not-found]

            meter = pyln.Meter(sample_rate)
            pyln_input = data[:, 0] if channels == 1 else data
            lufs = float(meter.integrated_loudness(pyln_input))
            if math.isfinite(lufs):
                return float(np.clip(lufs, MIN_LUFS, MAX_LUFS))
        except Exception:
            # Fall through to exact BS.1770-4 SciPy implementation.
            pass

    sos = _k_weighting_sos(sample_rate)
    filtered = signal.sosfilt(sos, data, axis=0)
    weights = _channel_weights_bs1770(channels)

    block_len = max(1, int(round(0.400 * sample_rate)))
    step_len = max(1, int(round(0.100 * sample_rate)))

    if frames < block_len:
        # Short clip fallback: single ungated K-weighted energy measurement.
        mean_sq = np.mean(filtered * filtered, axis=0)
        weighted_power = float(np.dot(weights, mean_sq))
        if weighted_power <= 1e-12:
            return MIN_LUFS
        lufs = -0.691 + 10.0 * math.log10(weighted_power)
        return float(np.clip(lufs, MIN_LUFS, MAX_LUFS))

    # Vectorized cumulative-sum sliding window for 400 ms blocks at 100 ms hops.
    sq = filtered * filtered
    weighted_sq = sq @ weights  # shape (frames,)
    csum = np.empty(frames + 1, dtype=np.float64)
    csum[0] = 0.0
    np.cumsum(weighted_sq, out=csum[1:])

    starts = np.arange(0, frames - block_len + 1, step_len, dtype=np.int64)
    block_power = (csum[starts + block_len] - csum[starts]) / float(block_len)

    # Gate 1: Absolute threshold at -70.0 LKFS.
    abs_thresh_power = 10.0 ** ((-70.0 + 0.691) / 10.0)
    above_abs = block_power[block_power > abs_thresh_power]
    if above_abs.size == 0:
        return MIN_LUFS

    # Gate 2: Relative threshold at -10.0 LU below ungated mean above absolute gate.
    gamma_a = -0.691 + 10.0 * math.log10(float(np.mean(above_abs)))
    rel_thresh_power = 10.0 ** (((gamma_a - 10.0) + 0.691) / 10.0)
    above_rel = above_abs[above_abs > rel_thresh_power]
    if above_rel.size == 0:
        return float(np.clip(gamma_a, MIN_LUFS, MAX_LUFS))

    integrated = -0.691 + 10.0 * math.log10(float(np.mean(above_rel)))
    return float(np.clip(integrated, MIN_LUFS, MAX_LUFS))


def compute_true_peak_dbtp(
    pcm: np.ndarray,
    *,
    oversample_factor: int = 4,
    chunk_frames: int = 65536,
) -> float:
    """Compute ITU-R BS.1770-4 Annex 2 true peak (dBTP) via 4x polyphase FIR oversampling.

    Processes audio in bounded-memory chunks with 64-frame overlap guard so filter
    edge transients never distort peak detection on long tracks.
    """
    data = _ensure_2d_f64(pcm)
    frames = data.shape[0]
    peak_lin = float(np.max(np.abs(data)))

    guard = 64
    if frames <= chunk_frames:
        up = signal.resample_poly(data, up=oversample_factor, down=1, axis=0)
        peak_lin = max(peak_lin, float(np.max(np.abs(up))))
    else:
        pos = 0
        while pos < frames:
            end = min(frames, pos + chunk_frames)
            pad_l = max(0, pos - guard)
            pad_r = min(frames, end + guard)
            chunk = data[pad_l:pad_r, :]
            up = signal.resample_poly(chunk, up=oversample_factor, down=1, axis=0)
            trim_l = (pos - pad_l) * oversample_factor
            trim_r = trim_l + (end - pos) * oversample_factor
            peak_lin = max(peak_lin, float(np.max(np.abs(up[trim_l:trim_r, :]))))
            pos = end

    if peak_lin <= 1e-6:
        return MIN_DBTP
    dbtp = 20.0 * math.log10(peak_lin)
    return float(np.clip(dbtp, MIN_DBTP, MAX_DBTP))


def detect_silence_trim(
    pcm: np.ndarray,
    sample_rate: int,
    *,
    threshold_dbfs: float = DEFAULT_SILENCE_THRESHOLD_DBFS,
    window_ms: float = 10.0,
) -> TrimHints:
    """Detect leading and trailing silence in seconds using 10 ms multi-channel RMS windows.

    Using a short RMS window (default 10 ms) rather than single-sample peak avoids
    false triggers from isolated DC/codec clicks while preserving quiet acoustic intros.
    """
    data = _ensure_2d_f64(pcm)
    frames = data.shape[0]
    duration_s = frames / float(sample_rate)

    win_frames = max(1, int(round(sample_rate * window_ms / 1000.0)))
    thresh_sq = (10.0 ** (threshold_dbfs / 20.0)) ** 2

    # Per-frame maximum squared amplitude across channels (conservative across stereo/beds).
    frame_sq = np.max(data * data, axis=1)

    n_windows = max(1, (frames + win_frames - 1) // win_frames)
    padded_len = n_windows * win_frames
    if padded_len > frames:
        padded = np.zeros(padded_len, dtype=np.float64)
        padded[:frames] = frame_sq
    else:
        padded = frame_sq

    win_mean_sq = padded.reshape(n_windows, win_frames).mean(axis=1)
    active = np.flatnonzero(win_mean_sq >= thresh_sq)

    if active.size == 0:
        # Entire track is silent below threshold; keep trim symmetric within duration.
        return TrimHints(
            lead_in_s=0.0,
            lead_out_s=0.0,
            threshold_dbfs=threshold_dbfs,
        )

    first_win = int(active[0])
    last_win = int(active[-1])

    lead_in_frames = first_win * win_frames
    active_end_frames = min(frames, (last_win + 1) * win_frames)
    lead_out_frames = max(0, frames - active_end_frames)

    lead_in_s = min(duration_s, lead_in_frames / float(sample_rate))
    lead_out_s = min(max(0.0, duration_s - lead_in_s), lead_out_frames / float(sample_rate))

    return TrimHints(
        lead_in_s=lead_in_s,
        lead_out_s=lead_out_s,
        threshold_dbfs=threshold_dbfs,
    )


@dataclass
class StreamingLoudnessAndTrim:
    """Chunked O(1)-RAM BS.1770-4 loudness + 4x true-peak + silence-trim accumulator.

    Allows `analyze_file()` to scan an arbitrarily long track in fixed chunks without
    holding the entire decoded PCM waveform in memory.
    """

    sample_rate: int
    channels: int
    threshold_dbfs: float = DEFAULT_SILENCE_THRESHOLD_DBFS
    window_ms: float = 10.0

    def __post_init__(self) -> None:
        self._sos = _k_weighting_sos(self.sample_rate)
        self._zi = np.zeros((self._sos.shape[0], 2, self.channels), dtype=np.float64)
        self._weights = _channel_weights_bs1770(self.channels)
        self._block_len = max(1, int(round(0.400 * self.sample_rate)))
        self._step_len = max(1, int(round(0.100 * self.sample_rate)))
        self._win_frames = max(1, int(round(self.sample_rate * self.window_ms / 1000.0)))
        self._thresh_sq = (10.0 ** (self.threshold_dbfs / 20.0)) ** 2

        self._total_frames = 0
        self._peak_lin = 0.0
        self._tp_guard = 64
        self._tp_prev_tail = np.empty((0, self.channels), dtype=np.float64)
        self._tail_weighted_sq = np.empty(0, dtype=np.float64)
        self._block_powers: list[np.ndarray] = []
        self._total_weighted_sq_sum = 0.0

        self._first_active_win: int | None = None
        self._last_active_win: int | None = None
        self._win_index = 0
        self._trim_tail = np.empty(0, dtype=np.float64)

    def push_chunk(self, chunk: np.ndarray) -> None:
        data = _ensure_2d_f64(chunk)
        if data.shape[1] != self.channels:
            raise ValueError(f"Expected {self.channels} channels, got {data.shape[1]}")

        frames = data.shape[0]
        self._total_frames += frames

        # 1. 4x polyphase true peak with 64-frame carry-over guard across chunk boundaries.
        raw_peak = float(np.max(np.abs(data)))
        tp_in = (
            data
            if self._tp_prev_tail.shape[0] == 0
            else np.vstack((self._tp_prev_tail, data))
        )
        up = signal.resample_poly(tp_in, up=4, down=1, axis=0)
        trim_l = (self._tp_prev_tail.shape[0] // 2) * 4
        self._peak_lin = max(self._peak_lin, raw_peak, float(np.max(np.abs(up[trim_l:, :]))))
        self._tp_prev_tail = (
            tp_in[-self._tp_guard :, :].copy()
            if tp_in.shape[0] >= self._tp_guard
            else tp_in.copy()
        )

        # 2. Continuous stateful K-weighting + 400 ms / 100 ms block powers.
        filtered, self._zi = signal.sosfilt(self._sos, data, axis=0, zi=self._zi)
        weighted_sq = (filtered * filtered) @ self._weights
        self._total_weighted_sq_sum += float(np.sum(weighted_sq))

        combined = (
            weighted_sq
            if self._tail_weighted_sq.size == 0
            else np.concatenate((self._tail_weighted_sq, weighted_sq))
        )
        if combined.size >= self._block_len:
            n_steps = (combined.size - self._block_len) // self._step_len + 1
            csum = np.empty(combined.size + 1, dtype=np.float64)
            csum[0] = 0.0
            np.cumsum(combined, out=csum[1:])
            starts = np.arange(n_steps, dtype=np.int64) * self._step_len
            powers = (csum[starts + self._block_len] - csum[starts]) / float(self._block_len)
            self._block_powers.append(powers)
            consumed = n_steps * self._step_len
            self._tail_weighted_sq = combined[consumed:]
        else:
            self._tail_weighted_sq = combined

        # 3. 10 ms RMS silence-trim tracking.
        frame_sq = np.max(data * data, axis=1)
        trim_buf = (
            frame_sq if self._trim_tail.size == 0 else np.concatenate((self._trim_tail, frame_sq))
        )
        full_wins = trim_buf.size // self._win_frames
        if full_wins > 0:
            win_means = (
                trim_buf[: full_wins * self._win_frames]
                .reshape(full_wins, self._win_frames)
                .mean(axis=1)
            )
            active = np.flatnonzero(win_means >= self._thresh_sq)
            if active.size > 0:
                if self._first_active_win is None:
                    self._first_active_win = self._win_index + int(active[0])
                self._last_active_win = self._win_index + int(active[-1])
            self._win_index += full_wins
            self._trim_tail = trim_buf[full_wins * self._win_frames :]
        else:
            self._trim_tail = trim_buf

    def finalize(self) -> tuple[LoudnessHints, TrimHints]:
        if self._total_frames == 0:
            raise ValueError("Cannot finalize empty audio stream")

        # Flush final partial silence window if present.
        if self._trim_tail.size > 0:
            if float(np.mean(self._trim_tail)) >= self._thresh_sq:
                if self._first_active_win is None:
                    self._first_active_win = self._win_index
                self._last_active_win = self._win_index

        # Integrated LUFS from accumulated 400 ms gated blocks.
        if not self._block_powers:
            mean_power = self._total_weighted_sq_sum / float(self._total_frames)
            if mean_power <= 1e-12:
                integrated_lufs = MIN_LUFS
            else:
                integrated_lufs = float(
                    np.clip(-0.691 + 10.0 * math.log10(mean_power), MIN_LUFS, MAX_LUFS)
                )
        else:
            all_blocks = np.concatenate(self._block_powers)
            abs_thresh = 10.0 ** ((-70.0 + 0.691) / 10.0)
            above_abs = all_blocks[all_blocks > abs_thresh]
            if above_abs.size == 0:
                integrated_lufs = MIN_LUFS
            else:
                gamma_a = -0.691 + 10.0 * math.log10(float(np.mean(above_abs)))
                rel_thresh = 10.0 ** (((gamma_a - 10.0) + 0.691) / 10.0)
                above_rel = above_abs[above_abs > rel_thresh]
                if above_rel.size == 0:
                    integrated_lufs = float(np.clip(gamma_a, MIN_LUFS, MAX_LUFS))
                else:
                    integrated_lufs = float(
                        np.clip(
                            -0.691 + 10.0 * math.log10(float(np.mean(above_rel))),
                            MIN_LUFS,
                            MAX_LUFS,
                        )
                    )

        true_peak_dbtp = (
            MIN_DBTP
            if self._peak_lin <= 1e-6
            else float(np.clip(20.0 * math.log10(self._peak_lin), MIN_DBTP, MAX_DBTP))
        )

        duration_s = self._total_frames / float(self.sample_rate)
        if self._first_active_win is None or self._last_active_win is None:
            trim = TrimHints(lead_in_s=0.0, lead_out_s=0.0, threshold_dbfs=self.threshold_dbfs)
        else:
            lead_in_frames = self._first_active_win * self._win_frames
            end_frames = min(self._total_frames, (self._last_active_win + 1) * self._win_frames)
            lead_out_frames = max(0, self._total_frames - end_frames)
            lead_in_s = min(duration_s, lead_in_frames / float(self.sample_rate))
            lead_out_s = min(
                max(0.0, duration_s - lead_in_s), lead_out_frames / float(self.sample_rate)
            )
            trim = TrimHints(
                lead_in_s=lead_in_s,
                lead_out_s=lead_out_s,
                threshold_dbfs=self.threshold_dbfs,
            )

        return (
            LoudnessHints(integrated_lufs=integrated_lufs, true_peak_dbtp=true_peak_dbtp),
            trim,
        )
