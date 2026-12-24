"""Defensive JSON parsers for InnerTube responses (search, browse, next, player).

Handles YouTube Music (`WEB_REMIX`) and standard YouTube (`WEB`) renderer shapes
safely without raising on missing or changed nested keys. Strictly rejects DRM or
cipher-only formats instead of attempting any circumvention or signature cracking.
"""

from __future__ import annotations

import re
from datetime import datetime, timedelta, timezone
from typing import Any
from urllib.parse import parse_qs, urlparse

from app.schemas.ytdlp import ResolvedStream, SearchItem
from app.services.innertube.errors import (
    InnerTubeError,
    InnerTubeErrorCode,
    map_playability_error,
)

_VIDEO_ID_RE = re.compile(r"^[A-Za-z0-9_-]{11}$")
_DURATION_RE = re.compile(r"^(?:(\d+):)?(\d{1,2}):(\d{2})$")

_QUALITY_BITRATE_CAP_KBPS = {
    "low": 72,
    "normal": 136,
    "high": 200,
    "best": 1000,
}

_PODCAST_KEYWORDS = ("podcast", "episode", "interview", "ep.", "ep ")


def _extract_runs_text(node: Any) -> str | None:
    if isinstance(node, str):
        cleaned = node.strip()
        return cleaned or None
    if not isinstance(node, dict):
        return None
    simple = node.get("simpleText")
    if isinstance(simple, str) and simple.strip():
        return simple.strip()
    runs = node.get("runs")
    if isinstance(runs, list):
        text = "".join(str(r.get("text") or "") for r in runs if isinstance(r, dict)).strip()
        return text or None
    return None


def _pick_best_thumbnail(node: Any) -> str | None:
    thumbs: list[dict[str, Any]] = []
    if isinstance(node, list):
        thumbs = [t for t in node if isinstance(t, dict) and t.get("url")]
    elif isinstance(node, dict):
        nested = node.get("thumbnails")
        if isinstance(nested, list):
            thumbs = [t for t in nested if isinstance(t, dict) and t.get("url")]
        elif isinstance(node.get("musicThumbnailRenderer"), dict):
            return _pick_best_thumbnail(node["musicThumbnailRenderer"].get("thumbnail"))
    if not thumbs:
        return None
    best = max(thumbs, key=lambda t: int(t.get("width") or 0) * int(t.get("height") or 0))
    url = str(best.get("url") or "").strip()
    if url.startswith("//"):
        url = f"https:{url}"
    return url if url.startswith("https://") else None


def parse_duration_label(label: str | None) -> float | None:
    if not label:
        return None
    cleaned = label.strip()
    match = _DURATION_RE.fullmatch(cleaned)
    if not match:
        return None
    hours = int(match.group(1) or 0)
    minutes = int(match.group(2))
    seconds = int(match.group(3))
    total = hours * 3600 + minutes * 60 + seconds
    return float(total) if total > 0 else None


def _infer_kind(title: str, subtitle: str | None, duration_s: float | None) -> str:
    combined = f"{title} {subtitle or ''}".lower()
    if duration_s is not None and duration_s >= 1500.0:
        return "podcast"
    if any(kw in combined for kw in _PODCAST_KEYWORDS):
        return "podcast"
    return "music"


def _walk_renderers(obj: Any, target_keys: set[str], out: list[tuple[str, dict[str, Any]]]) -> None:
    if isinstance(obj, dict):
        for key, value in obj.items():
            if key in target_keys and isinstance(value, dict):
                out.append((key, value))
            else:
                _walk_renderers(value, target_keys, out)
    elif isinstance(obj, list):
        for item in obj:
            _walk_renderers(item, target_keys, out)


def _parse_music_responsive_item(renderer: dict[str, Any]) -> SearchItem | None:
    flex_cols = renderer.get("flexColumns") or []
    title: str | None = None
    artist: str | None = None
    duration_s: float | None = None

    if isinstance(flex_cols, list) and flex_cols:
        col0 = flex_cols[0]
        if isinstance(col0, dict):
            title = _extract_runs_text(
                (col0.get("musicResponsiveListItemFlexColumnRenderer") or {}).get("text")
            )
        if len(flex_cols) > 1 and isinstance(flex_cols[1], dict):
            sub_runs = (
                (flex_cols[1].get("musicResponsiveListItemFlexColumnRenderer") or {})
                .get("text", {})
                .get("runs")
                or []
            )
            parts = [str(r.get("text") or "").strip() for r in sub_runs if isinstance(r, dict)]
            # Skip bullet separators and pull duration if present
            cleaned_parts: list[str] = []
            for p in parts:
                if not p or p == "•":
                    continue
                parsed_dur = parse_duration_label(p)
                if parsed_dur is not None and duration_s is None:
                    duration_s = parsed_dur
                else:
                    cleaned_parts.append(p)
            if cleaned_parts:
                # First token is often "Song" / "Video" / "Album" / "Playlist"
                skip_types = {"song", "video", "album", "single", "ep", "playlist", "episode", "artist"}
                if cleaned_parts[0].lower() in skip_types and len(cleaned_parts) > 1:
                    artist = cleaned_parts[1]
                else:
                    artist = cleaned_parts[0]

    playlist_item = renderer.get("playlistItemData") or {}
    video_id = str(playlist_item.get("videoId") or "").strip() or None
    nav_endpoint = renderer.get("navigationEndpoint") or {}
    watch_ep = nav_endpoint.get("watchEndpoint") or {}
    if not video_id:
        video_id = str(watch_ep.get("videoId") or "").strip() or None
    if not video_id:
        overlay_ep = (
            (((renderer.get("overlay") or {}).get("musicItemThumbnailOverlayRenderer") or {})
             .get("content") or {})
            .get("musicPlayButtonRenderer") or {}
        ).get("playNavigationEndpoint") or {}
        video_id = str((overlay_ep.get("watchEndpoint") or {}).get("videoId") or "").strip() or None
    if not video_id and isinstance(flex_cols, list) and flex_cols:
        first_runs = (
            ((flex_cols[0].get("musicResponsiveListItemFlexColumnRenderer") or {}).get("text") or {})
            .get("runs")
            or []
        )
        for run in first_runs:
            if isinstance(run, dict):
                cand = str(
                    ((run.get("navigationEndpoint") or {}).get("watchEndpoint") or {}).get("videoId") or ""
                ).strip()
                if cand:
                    video_id = cand
                    break

    if duration_s is None:
        fixed_cols = renderer.get("fixedColumns") or []
        if isinstance(fixed_cols, list):
            for col in fixed_cols:
                if isinstance(col, dict):
                    fixed_txt = _extract_runs_text(
                        (col.get("musicResponsiveListItemFixedColumnRenderer") or {}).get("text")
                    )
                    parsed_dur = parse_duration_label(fixed_txt)
                    if parsed_dur is not None:
                        duration_s = parsed_dur
                        break

    browse_ep = nav_endpoint.get("browseEndpoint") or {}
    browse_id = str(browse_ep.get("browseId") or "").strip() or None
    playlist_id = None
    if browse_id and browse_id.startswith("VL"):
        playlist_id = browse_id[2:]
    elif watch_ep.get("playlistId") and not video_id:
        playlist_id = str(watch_ep["playlistId"]).strip()

    if not title:
        return None
    if video_id and not _VIDEO_ID_RE.fullmatch(video_id):
        video_id = None
    if not video_id and not playlist_id:
        return None

    thumb = _pick_best_thumbnail(renderer.get("thumbnail"))
    kind = _infer_kind(title, artist, duration_s)
    result_type = "playlist" if (playlist_id and not video_id) else ("episode" if kind == "podcast" else "track")

    return SearchItem(
        video_id=video_id,
        playlist_id=playlist_id if result_type == "playlist" else None,
        result_type=result_type,  # type: ignore[arg-type]
        title=title,
        channel_or_author=artist,
        duration_s=duration_s,
        thumbnail_url=thumb,
        kind=kind,  # type: ignore[arg-type]
    )


def _parse_music_two_row_item(renderer: dict[str, Any]) -> SearchItem | None:
    title = _extract_runs_text(renderer.get("title"))
    subtitle = _extract_runs_text(renderer.get("subtitle"))
    if not title:
        return None
    nav = renderer.get("navigationEndpoint") or {}
    watch_ep = nav.get("watchEndpoint") or {}
    browse_ep = nav.get("browseEndpoint") or {}

    video_id = str(watch_ep.get("videoId") or "").strip() or None
    if video_id and not _VIDEO_ID_RE.fullmatch(video_id):
        video_id = None
    browse_id = str(browse_ep.get("browseId") or "").strip() or None
    playlist_id = browse_id[2:] if (browse_id and browse_id.startswith("VL")) else None

    if not video_id and not playlist_id:
        return None

    thumb = _pick_best_thumbnail(renderer.get("thumbnailRenderer"))
    kind = _infer_kind(title, subtitle, None)
    result_type = "playlist" if (playlist_id and not video_id) else ("episode" if kind == "podcast" else "track")

    return SearchItem(
        video_id=video_id,
        playlist_id=playlist_id if result_type == "playlist" else None,
        result_type=result_type,  # type: ignore[arg-type]
        title=title,
        channel_or_author=subtitle,
        thumbnail_url=thumb,
        kind=kind,  # type: ignore[arg-type]
    )


def _parse_video_renderer(renderer: dict[str, Any]) -> SearchItem | None:
    video_id = str(renderer.get("videoId") or "").strip()
    if not _VIDEO_ID_RE.fullmatch(video_id):
        return None
    title = _extract_runs_text(renderer.get("title"))
    if not title:
        return None
    author = (
        _extract_runs_text(renderer.get("ownerText"))
        or _extract_runs_text(renderer.get("longBylineText"))
        or _extract_runs_text(renderer.get("shortBylineText"))
    )
    duration_s = parse_duration_label(_extract_runs_text(renderer.get("lengthText")))
    thumb = _pick_best_thumbnail(renderer.get("thumbnail"))
    kind = _infer_kind(title, author, duration_s)
    return SearchItem(
        video_id=video_id,
        result_type="episode" if kind == "podcast" else "track",
        title=title,
        channel_or_author=author,
        duration_s=duration_s,
        thumbnail_url=thumb,
        kind=kind,  # type: ignore[arg-type]
    )


def _parse_playlist_renderer(renderer: dict[str, Any]) -> SearchItem | None:
    playlist_id = str(renderer.get("playlistId") or "").strip()
    title = _extract_runs_text(renderer.get("title"))
    if not playlist_id or not title:
        return None
    author = _extract_runs_text(renderer.get("shortBylineText")) or _extract_runs_text(
        renderer.get("longBylineText")
    )
    thumb = _pick_best_thumbnail(renderer.get("thumbnails") or renderer.get("thumbnail"))
    return SearchItem(
        video_id=None,
        playlist_id=playlist_id,
        result_type="playlist",
        title=title,
        channel_or_author=author,
        thumbnail_url=thumb,
        kind="music",
    )


def _parse_playlist_panel_video(renderer: dict[str, Any]) -> SearchItem | None:
    video_id = str(renderer.get("videoId") or "").strip()
    if not _VIDEO_ID_RE.fullmatch(video_id):
        return None
    title = _extract_runs_text(renderer.get("title"))
    if not title:
        return None
    author = _extract_runs_text(renderer.get("shortBylineText")) or _extract_runs_text(
        renderer.get("longBylineText")
    )
    duration_s = parse_duration_label(_extract_runs_text(renderer.get("lengthText")))
    thumb = _pick_best_thumbnail(renderer.get("thumbnail"))
    kind = _infer_kind(title, author, duration_s)
    return SearchItem(
        video_id=video_id,
        result_type="episode" if kind == "podcast" else "track",
        title=title,
        channel_or_author=author,
        duration_s=duration_s,
        thumbnail_url=thumb,
        kind=kind,  # type: ignore[arg-type]
    )


def parse_search_items(raw: dict[str, Any], *, kind: str = "all", limit: int = 20) -> list[SearchItem]:
    """Extracts normalized, deduplicated SearchItem objects from InnerTube search/browse JSON."""
    matched: list[tuple[str, dict[str, Any]]] = []
    _walk_renderers(
        raw,
        {
            "musicCardShelfRenderer",
            "musicResponsiveListItemRenderer",
            "musicTwoRowItemRenderer",
            "videoRenderer",
            "playlistRenderer",
        },
        matched,
    )

    items: list[SearchItem] = []
    seen: set[str] = set()
    for renderer_name, payload in matched:
        if len(items) >= limit:
            break
        if renderer_name == "musicCardShelfRenderer":
            on_tap = payload.get("onTap") or {}
            vid = str((on_tap.get("watchEndpoint") or {}).get("videoId") or "").strip()
            t = _extract_runs_text(payload.get("title"))
            if vid and _VIDEO_ID_RE.fullmatch(vid) and t:
                sub = _extract_runs_text(payload.get("subtitle"))
                k = _infer_kind(t, sub, None)
                parsed = SearchItem(
                    video_id=vid,
                    result_type="episode" if k == "podcast" else "track",
                    title=t,
                    channel_or_author=sub,
                    thumbnail_url=_pick_best_thumbnail(payload.get("thumbnail")),
                    kind=k,  # type: ignore[arg-type]
                )
            else:
                parsed = None
        elif renderer_name == "musicResponsiveListItemRenderer":
            parsed = _parse_music_responsive_item(payload)
        elif renderer_name == "musicTwoRowItemRenderer":
            parsed = _parse_music_two_row_item(payload)
        elif renderer_name == "videoRenderer":
            parsed = _parse_video_renderer(payload)
        else:
            parsed = _parse_playlist_renderer(payload)

        if parsed is None:
            continue
        if kind != "all" and parsed.kind != kind:
            continue
        dedupe_key = parsed.video_id or f"pl:{parsed.playlist_id}"
        if dedupe_key in seen:
            continue
        seen.add(dedupe_key)
        items.append(parsed)
    return items


def parse_watch_next_items(raw: dict[str, Any], *, limit: int = 25) -> list[SearchItem]:
    """Extracts Up Next / radio tracks from an InnerTube `next` response."""
    matched: list[tuple[str, dict[str, Any]]] = []
    _walk_renderers(raw, {"playlistPanelVideoRenderer"}, matched)
    items: list[SearchItem] = []
    seen: set[str] = set()
    for _, payload in matched:
        if len(items) >= limit:
            break
        parsed = _parse_playlist_panel_video(payload)
        if parsed is None or not parsed.video_id or parsed.video_id in seen:
            continue
        seen.add(parsed.video_id)
        items.append(parsed)
    return items


def _normalize_codec(mime_type: str) -> tuple[str, str]:
    lowered = mime_type.lower()
    base_mime = lowered.split(";")[0].strip()
    container = "webm" if "webm" in base_mime else ("m4a" if "mp4" in base_mime else "audio")
    if "opus" in lowered:
        return "opus", container
    if "mp4a" in lowered or "aac" in lowered or "audio/mp4" in base_mime:
        return "aac", "m4a"
    if "vorbis" in lowered:
        return "vorbis", "webm"
    return container, container


def _extract_expiry(url: str, expires_in_seconds: Any, fallback_ttl_s: int) -> datetime:
    now = datetime.now(timezone.utc)
    try:
        parsed_qs = parse_qs(urlparse(url).query)
        raw_exp = parsed_qs.get("expire", [None])[0]
        if raw_exp and str(raw_exp).isdigit():
            dt = datetime.fromtimestamp(int(raw_exp), tz=timezone.utc)
            if dt > now:
                return dt
    except Exception:
        pass
    try:
        if expires_in_seconds is not None and int(expires_in_seconds) > 0:
            return now + timedelta(seconds=int(expires_in_seconds))
    except Exception:
        pass
    return now + timedelta(seconds=fallback_ttl_s)


def parse_player_stream(
    raw: dict[str, Any],
    *,
    video_id: str,
    kind: str,
    quality: str,
    accept_codecs: list[str] | None,
    resolver_version: str,
    fallback_ttl_s: int,
) -> ResolvedStream:
    """Maps an InnerTube `player` payload to ResolvedStream using direct HTTPS audio URLs only.

    Refuses DRM-protected or signatureCipher-only formats without attempting circumvention.
    """
    playability = raw.get("playabilityStatus") or {}
    play_err = map_playability_error(playability)
    if play_err is not None:
        raise play_err

    details = raw.get("videoDetails") or {}
    if not details:
        raise InnerTubeError(
            code=InnerTubeErrorCode.UNAVAILABLE,
            http_status=404,
            message="Video details missing from InnerTube response.",
            recovery_action="remove_from_queue",
            retryable=False,
            is_fallback_eligible=True,
        )

    if details.get("isLiveContent") and details.get("isLive"):
        raise InnerTubeError(
            code=InnerTubeErrorCode.LIVE_STREAM,
            http_status=422,
            message="Live streams are not supported.",
            recovery_action="show_live_unsupported",
            retryable=False,
        )

    streaming = raw.get("streamingData") or {}
    adaptive = streaming.get("adaptiveFormats") or []
    audio_formats = [
        f
        for f in adaptive
        if isinstance(f, dict) and str(f.get("mimeType") or "").lower().startswith("audio/")
    ]
    if not audio_formats:
        raise InnerTubeError(
            code=InnerTubeErrorCode.NO_AUDIO_FORMAT,
            http_status=422,
            message="No audio-only format returned by InnerTube.",
            recovery_action="show_no_audio",
            retryable=False,
            is_fallback_eligible=True,
        )

    direct_unencrypted: list[dict[str, Any]] = []
    saw_cipher_or_drm = False
    for fmt in audio_formats:
        if fmt.get("drmFamilies"):
            saw_cipher_or_drm = True
            continue
        url = str(fmt.get("url") or "").strip()
        if not url:
            if fmt.get("signatureCipher") or fmt.get("cipher"):
                saw_cipher_or_drm = True
            continue
        if not url.startswith("https://"):
            continue
        direct_unencrypted.append(fmt)

    if not direct_unencrypted:
        if saw_cipher_or_drm:
            raise InnerTubeError(
                code=InnerTubeErrorCode.CIPHER_PROTECTED,
                http_status=422,
                message=(
                    "Stream is cipher- or DRM-protected in InnerTube response; "
                    "not circumventing protection."
                ),
                recovery_action="show_no_audio",
                retryable=False,
                is_cipher_protected=True,
                is_fallback_eligible=True,
            )
        raise InnerTubeError(
            code=InnerTubeErrorCode.NO_AUDIO_FORMAT,
            http_status=422,
            message="No direct audio-only URL available from InnerTube.",
            recovery_action="show_no_audio",
            retryable=False,
            is_fallback_eligible=True,
        )

    # Sort descending by bitrate
    sorted_fmts = sorted(
        direct_unencrypted,
        key=lambda f: int((f.get("bitrate") or 0) // 1000),
        reverse=True,
    )

    accepted = {c.strip().lower() for c in (accept_codecs or []) if c.strip()}
    if accepted:
        codec_matched = [f for f in sorted_fmts if _normalize_codec(str(f.get("mimeType") or ""))[0] in accepted]
        pool = codec_matched if codec_matched else sorted_fmts
    else:
        pool = sorted_fmts

    cap = _QUALITY_BITRATE_CAP_KBPS.get(quality, 200)
    under_cap = [f for f in pool if int((f.get("bitrate") or 0) // 1000) <= cap]
    selected = under_cap[0] if under_cap else pool[-1]

    raw_mime = str(selected.get("mimeType") or "audio/webm")
    codec, container = _normalize_codec(raw_mime)
    base_mime = raw_mime.split(";")[0].strip()
    url = str(selected["url"]).strip()
    bitrate_kbps = max(1, int(selected["bitrate"]) // 1000) if selected.get("bitrate") else None
    sample_rate = int(selected["audioSampleRate"]) if str(selected.get("audioSampleRate") or "").isdigit() else None
    channels = int(selected["audioChannels"]) if str(selected.get("audioChannels") or "").isdigit() else 2
    content_length = int(selected["contentLength"]) if str(selected.get("contentLength") or "").isdigit() else None

    length_raw = details.get("lengthSeconds")
    duration_s = float(int(length_raw)) if str(length_raw or "").isdigit() else 0.0
    if duration_s <= 0.0 and str(selected.get("approxDurationMs") or "").isdigit():
        duration_s = int(selected["approxDurationMs"]) / 1000.0

    loudness_raw = selected.get("loudnessDb")
    if loudness_raw is None:
        loudness_raw = ((raw.get("playerConfig") or {}).get("audioConfig") or {}).get("loudnessDb")
    loudness = float(loudness_raw) if isinstance(loudness_raw, (int, float)) else None

    now = datetime.now(timezone.utc)
    expires_at = _extract_expiry(url, streaming.get("expiresInSeconds"), fallback_ttl_s)

    return ResolvedStream(
        video_id=video_id,
        kind=kind,  # type: ignore[arg-type]
        codec=codec,
        container=container,
        bitrate_kbps=bitrate_kbps,
        sample_rate=sample_rate,
        channels=channels,
        duration_s=duration_s,
        content_length=content_length,
        loudness=loudness,
        expires_at=expires_at,
        resolver_version=resolver_version,
        resolved_at=now,
        quality=quality,  # type: ignore[arg-type]
        mime_type=base_mime,
        upstream_url=url,
        upstream_headers={"User-Agent": "Mozilla/5.0"},
    )
