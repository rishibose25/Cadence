"""Mapping from sanitized yt-dlp info_dict to Cadence response models (E2).

All mapping operates on `ydl.sanitize_info()` output (plain dicts, JSON-serializable).
Private upstream fields (URL, http_headers) are kept server-side only.
"""

from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime, timezone
from typing import Any
import re

from app.services.ytdlp.errors import normalized_ytdlp_version
from app.services.ytdlp.formats import AudioFormat, filter_audio_only, select_best_format
from app.services.ytdlp.validation import ValidatedResolveParams
from app.schemas.ytdlp import ResolvedStream, SearchItem, EpisodeItem, Chapter


# --- Helpers ---

def _parse_iso_timestamp(raw: str | None) -> datetime | None:
    if not raw:
        return None
    # yt-dlp timestamps: '20230101' or '2023-01-01' or '20230101120000'
    # Also handles Unix epoch strings from some extractors
    try:
        if raw.isdigit() and len(raw) >= 10:
            return datetime.fromtimestamp(int(raw), tz=timezone.utc)
    except ValueError:
        pass
    # Try common formats
    for fmt in ("%Y%m%d%H%M%S", "%Y%m%d", "%Y-%m-%dT%H:%M:%S%z", "%Y-%m-%d"):
        try:
            dt = datetime.strptime(raw, fmt)
            if dt.tzinfo is None:
                dt = dt.replace(tzinfo=timezone.utc)
            return dt
        except ValueError:
            continue
    return None


def _parse_duration(raw: Any) -> float | None:
    if raw is None:
        return None
    if isinstance(raw, (int, float)):
        return float(raw)
    if isinstance(raw, str):
        try:
            return float(raw)
        except ValueError:
            pass
    return None


def _parse_int(raw: Any) -> int | None:
    if raw is None:
        return None
    if isinstance(raw, int):
        return raw
    if isinstance(raw, str) and raw.isdigit():
        return int(raw)
    return None


def _extract_expires_at(url: str, fallback_ttl_s: int) -> datetime:
    """Extracts expiry from format URL query params (design: 'expire' or 'expires' epoch)."""
    # UNVERIFIED (U2) — design assumption; actual param name to be confirmed in E5 canary
    try:
        from urllib.parse import urlparse, parse_qs
        qs = parse_qs(urlparse(url).query)
        for key in ("expire", "expires", "expire_time", "expiration"):
            if key in qs:
                val = qs[key][0]
                if val.isdigit():
                    return datetime.fromtimestamp(int(val), tz=timezone.utc)
    except Exception:
        pass
    return datetime.now(timezone.utc) + __import__("datetime").timedelta(seconds=fallback_ttl_s)


def _map_chapters(chapters_raw: list[dict] | None) -> list[Chapter] | None:
    if not chapters_raw:
        return None
    result: list[Chapter] = []
    for ch in chapters_raw:
        if not isinstance(ch, dict):
            continue
        title = str(ch.get("title") or "Chapter")
        start = ch.get("start_time")
        end = ch.get("end_time")
        try:
            start_s = float(start) if start is not None else 0.0
        except (TypeError, ValueError):
            start_s = 0.0
        end_s = None
        if end is not None:
            try:
                end_s = float(end)
            except (TypeError, ValueError):
                pass
        result.append(Chapter(title=title, start_s=start_s, end_s=end_s))
    return result if result else None


# --- ResolvedStream mapping ---

@dataclass
class ResolveContext:
    params: ValidatedResolveParams
    fallback_ttl_s: int


def map_resolved_stream(
    info: dict[str, Any],
    ctx: ResolveContext,
) -> ResolvedStream:
    """Maps single-video yt-dlp info_dict to ResolvedStream (E2).

    `info` must be sanitized (ydl.sanitize_info) and from a single video extract
    (extract_flat=False). Private fields `url` and `http_headers` from chosen
    format are NOT included in the response; they stay server-side for proxying.
    """
    video_id = str(info.get("id") or "").strip()
    if not video_id:
        raise ValueError("Missing video_id in info_dict")

    # Re-validate matches requested
    if video_id != ctx.params.video_id:
        raise ValueError(f"Resolved video_id {video_id} != requested {ctx.params.video_id}")

    # Live/upcoming guard (V14)
    live_status = str(info.get("live_status") or "").lower()
    is_live = bool(info.get("is_live"))
    if live_status in {"is_live", "is_upcoming", "post_live"} or is_live:
        raise ValueError("Live/upcoming streams not supported")

    # Private guard
    availability = str(info.get("availability") or "").lower()
    if availability == "private":
        raise ValueError("Video is private")

    # Duration integrity
    duration = _parse_duration(info.get("duration"))
    if duration is None or duration <= 0:
        raise ValueError("Invalid or missing duration")

    # Format selection
    formats_raw = info.get("formats") or []
    audio_formats = filter_audio_only(formats_raw)
    if not audio_formats:
        raise ValueError("No audio-only format available")

    chosen = select_best_format(
        audio_formats,
        tier=ctx.params.quality,  # type: ignore[arg-type]
        accept_codecs=ctx.params.accept_codecs,
    )
    if not chosen:
        raise ValueError("No suitable audio format after ranking")

    # Integrity: reject previews/clips (design: 50% of expected bytes)
    expected_bytes = None
    if chosen.effective_bitrate and duration:
        expected_bytes = int((chosen.effective_bitrate * 1000 / 8) * duration)
    actual_bytes = chosen.filesize or chosen.filesize_approx
    if expected_bytes and actual_bytes and actual_bytes < expected_bytes * 0.5:
        raise ValueError("Format appears to be a preview/clip (size < 50% expected)")

    # Expiry
    expires_at = _extract_expires_at(chosen.url, ctx.fallback_ttl_s)

    # Chapters (UNVERIFIED U9)
    chapters = _map_chapters(info.get("chapters"))

    # Resolver version (V13)
    resolver_version = normalized_ytdlp_version()

    return ResolvedStream(
        video_id=video_id,
        kind=ctx.params.kind,  # type: ignore[arg-type]
        codec=chosen.codec_family,
        container=chosen.container,
        # yt-dlp reports fractional bitrates (e.g. 131.462); schema is int kbps.
        # Passing the float raised a pydantic ValidationError that resolve.py
        # mis-mapped to 404 Unavailable (found in E9 E2E live resolve).
        bitrate_kbps=int(round(chosen.effective_bitrate)) if chosen.effective_bitrate else None,
        sample_rate=chosen.asr,
        channels=chosen.channels,
        duration_s=duration,
        content_length=actual_bytes,
        loudness=chosen.loudness,
        chapters=chapters,
        expires_at=expires_at,
        resolver_version=resolver_version,
        resolved_at=datetime.now(timezone.utc),
        quality=ctx.params.quality,  # type: ignore[arg-type]
        mime_type=_mime_type_for_container(chosen.container),
        upstream_url=chosen.url,
        upstream_headers=chosen.http_headers,
    )


def _mime_type_for_container(container: str) -> str:
    ct = container.lower()
    if ct in ("webm", "mkv"):
        return "audio/webm"
    if ct in ("m4a", "mp4"):
        return "audio/mp4"
    if ct in ("mp3",):
        return "audio/mpeg"
    if ct in ("ogg", "oga"):
        return "audio/ogg"
    if ct in ("opus",):
        return "audio/opus"
    if ct in ("flac",):
        return "audio/flac"
    if ct in ("wav",):
        return "audio/wav"
    return "application/octet-stream"


# --- Search mapping ---

def map_search_results(
    info: dict[str, Any],
    query: str,
    kind: str,
    sort: str,
) -> list[SearchItem]:
    """Maps yt-dlp flat playlist/search result to SearchItem list (E2).

    `info` is from extract_flat=True extraction (search or playlist).
    Entries are expected to have `_type` in ('url', 'playlist') and `id`.
    """
    entries = info.get("entries") or []
    if not isinstance(entries, list):
        return []

    items: list[SearchItem] = []
    for entry in entries:
        if not isinstance(entry, dict):
            continue
        item = _map_search_entry(entry)
        if item:
            items.append(item)
    return items


def _map_search_entry(entry: dict[str, Any]) -> SearchItem | None:
    """Maps a single flat entry to SearchItem (heuristic, not yt-dlp fact)."""
    entry_id = str(entry.get("id") or "").strip()
    if not entry_id:
        return None

    # Determine ID type
    video_id = None
    playlist_id = None
    if VIDEO_ID_RE.fullmatch(entry_id):
        video_id = entry_id
    elif PLAYLIST_ID_RE.fullmatch(entry_id):
        playlist_id = entry_id
    else:
        # Unknown ID format — drop but don't error
        return None

    title = str(entry.get("title") or "").strip()
    if not title:
        return None

    # Channel/author
    channel = (
        entry.get("channel")
        or entry.get("uploader")
        or entry.get("uploader_id")
        or entry.get("channel_id")
    )
    channel_or_author = str(channel).strip() if channel else None

    # Duration (may be missing in flat entries — U8)
    duration = _parse_duration(entry.get("duration"))

    # Published date (UNVERIFIED U8 — flat entries may lack timestamp)
    published_at = None
    for key in ("timestamp", "upload_date", "release_timestamp", "release_date"):
        val = entry.get(key)
        if val:
            dt = _parse_iso_timestamp(str(val))
            if dt:
                published_at = dt
                break

    # Thumbnail (metadata-only URL; D5 decides passthrough vs proxy)
    thumbnail_url = None
    thumbs = entry.get("thumbnails")
    if isinstance(thumbs, list) and thumbs:
        # Prefer highest quality
        best = max(
            (t for t in thumbs if isinstance(t, dict) and t.get("url")),
            key=lambda t: (t.get("width") or 0) * (t.get("height") or 0),
            default=None,
        )
        if best and isinstance(best.get("url"), str):
            thumbnail_url = best["url"]

    # Heuristic result_type/kind inference (design, not yt-dlp fact)
    result_type, inferred_kind = _infer_type_and_kind(
        entry, video_id, playlist_id, duration
    )

    return SearchItem(
        video_id=video_id,
        playlist_id=playlist_id,
        result_type=result_type,
        title=title,
        channel_or_author=channel_or_author,
        duration_s=duration,
        published_at=published_at,
        thumbnail_url=thumbnail_url,
        kind=inferred_kind,
    )


# Import at module level for _infer_type_and_kind
VIDEO_ID_RE = re.compile(r"^[A-Za-z0-9_-]{11}$")
PLAYLIST_ID_RE = re.compile(r"^(PL|UU|OLAK|RD|FL|LL|WL)[A-Za-z0-9_-]{10,}$")


def _infer_type_and_kind(
    entry: dict[str, Any],
    video_id: str | None,
    playlist_id: str | None,
    duration: float | None,
) -> tuple[str, str]:
    """Heuristic inference (E2 design). Fixtures will pin expected outputs."""
    entry_type = str(entry.get("_type") or "").lower()
    if entry_type == "playlist" or playlist_id:
        # Could be a show (podcast) or music playlist/album
        # If duration is long and kind=podcast -> show
        return ("playlist", "music")  # default; podcast router handles shows
    if video_id:
        if duration and duration >= 1200:  # 20+ min
            return ("episode", "podcast")
        return ("track", "music")
    return ("track", "music")  # fallback


# --- Episode mapping (for /v1/podcasts/{id}/episodes) ---

def map_episodes(
    info: dict[str, Any],
    playlist_id: str,
) -> tuple[str | None, list[EpisodeItem]]:
    """Maps flat playlist extraction to episode list (E4).

    Returns (playlist_title, episodes). Expects extract_flat=True on playlist URL.
    """
    title = info.get("title")
    playlist_title = str(title).strip() if title else None

    entries = info.get("entries") or []
    episodes: list[EpisodeItem] = []
    for entry in entries:
        if not isinstance(entry, dict):
            continue
        ep = _map_episode_entry(entry)
        if ep:
            episodes.append(ep)
    return playlist_title, episodes


def _map_episode_entry(entry: dict[str, Any]) -> EpisodeItem | None:
    video_id = str(entry.get("id") or "").strip()
    if not video_id or not VIDEO_ID_RE.fullmatch(video_id):
        return None
    title = str(entry.get("title") or "").strip()
    if not title:
        return None

    duration = _parse_duration(entry.get("duration"))

    published_at = None
    for key in ("timestamp", "upload_date", "release_timestamp", "release_date"):
        val = entry.get(key)
        if val:
            dt = _parse_iso_timestamp(str(val))
            if dt:
                published_at = dt
                break

    channel = entry.get("channel") or entry.get("uploader") or entry.get("uploader_id")
    channel_or_author = str(channel).strip() if channel else None

    return EpisodeItem(
        video_id=video_id,
        title=title,
        duration_s=duration,
        published_at=published_at,
        channel_or_author=channel_or_author,
    )