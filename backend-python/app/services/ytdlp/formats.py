"""Audio-only format filtering and ranking (E2/R2).

Inspects yt-dlp format list, filters to audio-only, ranks by codec preference
then bitrate closeness to quality tier.
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Literal

QualityTier = Literal["low", "normal", "high", "best"]


# Design bitrate targets (kbps) — E2 tests will pin these
TIER_TARGET_KBPS: dict[QualityTier, int | None] = {
    "low": 64,
    "normal": 128,
    "high": 192,
    "best": None,  # max available
}

# Default codec preference order (client accept_codecs overrides)
DEFAULT_CODEC_PREF = ("opus", "aac", "mp4a", "vorbis", "mp3", "flac", "alac", "wav")


@dataclass(frozen=True)
class AudioFormat:
    """Normalized audio-only format from yt-dlp format dict (V14 fields)."""

    format_id: str
    url: str
    acodec: str
    vcodec: str | None
    ext: str
    abr: int | None  # average bitrate in kbps
    tbr: int | None  # total bitrate in kbps
    asr: int | None  # audio sample rate in Hz
    filesize: int | None
    filesize_approx: int | None
    http_headers: dict[str, str] | None
    # UNVERIFIED fields (U9) — may be None in pinned version
    channels: int | None = None
    loudness: float | None = None

    @property
    def is_audio_only(self) -> bool:
        # V14: acodec != 'none' and vcodec in (None, 'none')
        return (self.acodec and self.acodec.lower() != "none") and (
            self.vcodec is None or self.vcodec.lower() == "none"
        )

    @property
    def effective_bitrate(self) -> int | None:
        """Best available bitrate estimate."""
        if self.abr is not None:
            return self.abr
        if self.tbr is not None:
            return self.tbr
        if self.filesize and self.filesize > 0:
            # Can't estimate without duration — caller must provide
            return None
        if self.filesize_approx and self.filesize_approx > 0:
            return None
        return None

    @property
    def container(self) -> str:
        return self.ext or "unknown"

    @property
    def codec_family(self) -> str:
        """Normalized codec family for ranking."""
        c = (self.acodec or "").lower()
        if c.startswith("opus"):
            return "opus"
        if c.startswith("mp4a") or c.startswith("aac"):
            return "aac"
        if c.startswith("vorbis"):
            return "vorbis"
        if c.startswith("mp3"):
            return "mp3"
        if c.startswith("flac"):
            return "flac"
        if c.startswith("alac"):
            return "alac"
        if c.startswith("pcm") or c.startswith("wav"):
            return "wav"
        return c or "unknown"


def filter_audio_only(formats: list[dict]) -> list[AudioFormat]:
    """Filters yt-dlp format list to audio-only entries with non-empty URL."""
    result: list[AudioFormat] = []
    for f in formats:
        if not isinstance(f, dict):
            continue
        url = f.get("url")
        if not url:
            continue
        acodec = f.get("acodec")
        vcodec = f.get("vcodec")
        if not acodec or acodec == "none":
            continue
        if vcodec and vcodec != "none":
            continue
        # Normalize fields (all optional in yt-dlp)
        result.append(
            AudioFormat(
                format_id=str(f.get("format_id") or ""),
                url=str(url),
                acodec=str(acodec),
                vcodec=str(vcodec) if vcodec else None,
                ext=str(f.get("ext") or ""),
                abr=f.get("abr"),
                tbr=f.get("tbr"),
                asr=f.get("asr"),
                filesize=f.get("filesize"),
                filesize_approx=f.get("filesize_approx"),
                http_headers=f.get("http_headers"),
                channels=f.get("channels"),
                loudness=f.get("loudness"),
            )
        )
    return result


def rank_formats(
    formats: list[AudioFormat],
    tier: QualityTier,
    accept_codecs: list[str] | None = None,
) -> list[AudioFormat]:
    """Ranks audio-only formats by codec preference then bitrate closeness to tier."""
    if not formats:
        return []

    # Codec preference order
    codec_order = list(accept_codecs) if accept_codecs else list(DEFAULT_CODEC_PREF)

    def codec_rank(fmt: AudioFormat) -> int:
        fam = fmt.codec_family
        try:
            return codec_order.index(fam)
        except ValueError:
            return len(codec_order) + 100  # unknown codecs last

    target = TIER_TARGET_KBPS[tier]

    def bitrate_score(fmt: AudioFormat) -> float:
        br = fmt.effective_bitrate
        if br is None:
            return float("inf")  # unknown bitrate ranks last within codec
        if target is None:
            return -br  # best = max bitrate
        return abs(br - target)  # closeness to target

    # Sort: codec rank primary, bitrate score secondary, filesize known tertiary
    def sort_key(fmt: AudioFormat) -> tuple[int, float, int, str]:
        has_size = 0 if fmt.filesize else (1 if fmt.filesize_approx else 2)
        return (codec_rank(fmt), bitrate_score(fmt), has_size, fmt.format_id)

    return sorted(formats, key=sort_key)


def select_best_format(
    formats: list[AudioFormat],
    tier: QualityTier,
    accept_codecs: list[str] | None = None,
) -> AudioFormat | None:
    """Returns the top-ranked format or None if no audio-only formats."""
    ranked = rank_formats(formats, tier, accept_codecs)
    return ranked[0] if ranked else None


def estimate_bitrate_from_size(filesize: int, duration_s: float | None) -> int | None:
    """Estimates bitrate (kbps) from filesize and duration."""
    if not filesize or not duration_s or duration_s <= 0:
        return None
    return int((filesize * 8) / (duration_s * 1000))