"""Official YouTube Data API v3 metadata-only integration.

Uses YouTube Data API v3 solely for permitted catalog search and metadata
(titles, channels, thumbnails, duration, video/playlist/podcast metadata).
Never extracts audio streams, circumvents playback restrictions, or claims
full-length audio stream access.
"""

from __future__ import annotations

import os
import re
from dataclasses import dataclass
from typing import Any

from app.services.url_security import validate_safe_identifier

_ISO8601_DURATION_RE = re.compile(
    r"^PT(?:(?P<hours>\d+)H)?(?:(?P<minutes>\d+)M)?(?:(?P<seconds>\d+)S)?$"
)


def parse_iso8601_duration_seconds(raw: str | None) -> int | None:
    if not raw or not isinstance(raw, str):
        return None
    match = _ISO8601_DURATION_RE.fullmatch(raw.strip().upper())
    if not match:
        return None
    hours = int(match.group("hours") or 0)
    minutes = int(match.group("minutes") or 0)
    seconds = int(match.group("seconds") or 0)
    return hours * 3600 + minutes * 60 + seconds


def official_youtube_watch_url(video_id: str) -> str:
    clean = validate_safe_identifier(video_id.removeprefix("ytm:").removeprefix("yt:"), "video_id")
    return f"https://www.youtube.com/watch?v={clean}"


def official_youtube_playlist_url(playlist_id: str) -> str:
    clean = validate_safe_identifier(
        playlist_id.removeprefix("ytm:").removeprefix("yt:"), "playlist_id"
    )
    return f"https://www.youtube.com/playlist?list={clean}"


def pick_youtube_thumbnail(thumbnails: dict[str, Any] | None) -> str | None:
    if not isinstance(thumbnails, dict):
        return None
    for key in ("maxres", "standard", "high", "medium", "default"):
        entry = thumbnails.get(key)
        if isinstance(entry, dict) and isinstance(entry.get("url"), str) and entry["url"].strip():
            return entry["url"].strip()
    return None


@dataclass(frozen=True)
class YouTubeMetadataItem:
    """Normalized metadata-only record from YouTube Data API v3."""

    id: str
    source_id: str
    kind: str  # "video", "playlist", "podcast_show", "podcast_episode"
    title: str
    channel_title: str | None
    channel_id: str | None
    duration_seconds: int | None
    artwork_url: str | None
    official_watch_url: str
    metadata_only: bool = True
    badge_label: str = "Metadata only · YouTube"
    description: str | None = None
    published_at: str | None = None


def parse_youtube_v3_search_response(
    payload: dict[str, Any],
    *,
    durations_by_video_id: dict[str, int | None] | None = None,
    treat_as_podcast: bool = False,
) -> list[YouTubeMetadataItem]:
    """Normalize a YouTube Data API v3 `search.list` or `videos.list` JSON payload.

    Always produces metadata-only records (`metadata_only=True`, no audio stream URI).
    """
    durations = durations_by_video_id or {}
    items: list[YouTubeMetadataItem] = []

    for raw in payload.get("items") or []:
        if not isinstance(raw, dict):
            continue
        snippet = raw.get("snippet") or {}
        raw_id = raw.get("id")

        video_id: str | None = None
        playlist_id: str | None = None
        if isinstance(raw_id, dict):
            if raw_id.get("videoId"):
                video_id = str(raw_id["videoId"]).strip()
            elif raw_id.get("playlistId"):
                playlist_id = str(raw_id["playlistId"]).strip()
        elif isinstance(raw_id, str) and raw_id.strip():
            raw_kind = str(raw.get("kind") or "")
            if "playlist" in raw_kind:
                playlist_id = raw_id.strip()
            else:
                video_id = raw_id.strip()

        if not video_id and not playlist_id:
            continue

        title = str(snippet.get("title") or "").strip()
        if not title:
            continue

        channel_title = str(snippet.get("channelTitle") or "").strip() or None
        channel_id = str(snippet.get("channelId") or "").strip() or None
        artwork_url = pick_youtube_thumbnail(snippet.get("thumbnails"))
        description = str(snippet.get("description") or "").strip() or None
        published_at = str(snippet.get("publishedAt") or "").strip() or None

        content_details = raw.get("contentDetails") or {}
        duration_seconds = (
            durations.get(video_id)
            if video_id and video_id in durations
            else parse_iso8601_duration_seconds(content_details.get("duration"))
        )

        if playlist_id:
            items.append(
                YouTubeMetadataItem(
                    id=f"ytm:{playlist_id}",
                    source_id=playlist_id,
                    kind="podcast_show" if treat_as_podcast else "playlist",
                    title=title,
                    channel_title=channel_title,
                    channel_id=channel_id,
                    duration_seconds=None,
                    artwork_url=artwork_url,
                    official_watch_url=official_youtube_playlist_url(playlist_id),
                    metadata_only=True,
                    badge_label="Metadata only · YouTube",
                    description=description,
                    published_at=published_at,
                )
            )
        elif video_id:
            items.append(
                YouTubeMetadataItem(
                    id=f"ytm:{video_id}",
                    source_id=video_id,
                    kind="podcast_episode" if treat_as_podcast else "video",
                    title=title,
                    channel_title=channel_title,
                    channel_id=channel_id,
                    duration_seconds=duration_seconds,
                    artwork_url=artwork_url,
                    official_watch_url=official_youtube_watch_url(video_id),
                    metadata_only=True,
                    badge_label="Metadata only · YouTube",
                    description=description,
                    published_at=published_at,
                )
            )

    return items


class YouTubeDataApiV3Client:
    """Official YouTube Data API v3 metadata client (search/videos/playlists/podcasts).

    Requires `CADENCE_YOUTUBE_API_KEY` for live queries; never extracts or serves audio streams.
    """

    def __init__(
        self,
        api_key: str | None = None,
        base_url: str = "https://www.googleapis.com/youtube/v3",
        timeout_seconds: float = 8.0,
    ) -> None:
        env_key = os.getenv("CADENCE_YOUTUBE_API_KEY")
        self._api_key = (api_key or env_key or "").strip() or None
        self._base_url = base_url.rstrip("/")
        self._timeout_seconds = timeout_seconds

    @property
    def is_configured(self) -> bool:
        return bool(self._api_key)

    async def search_metadata(
        self,
        query: str,
        *,
        result_kind: str = "video",
        max_results: int = 15,
        treat_as_podcast: bool = False,
    ) -> list[YouTubeMetadataItem]:
        """Search YouTube Data API v3 for permitted metadata only."""
        if not self._api_key:
            return []

        import httpx

        search_type = "playlist" if result_kind in {"playlist", "podcast_show"} else "video"
        params = {
            "part": "snippet",
            "q": query,
            "type": search_type,
            "maxResults": max(1, min(max_results, 25)),
            "key": self._api_key,
        }
        async with httpx.AsyncClient(timeout=self._timeout_seconds) as client:
            resp = await client.get(f"{self._base_url}/search", params=params)
            resp.raise_for_status()
            payload = resp.json()

            durations: dict[str, int | None] = {}
            if search_type == "video":
                video_ids = [
                    str(item.get("id", {}).get("videoId") or "").strip()
                    for item in (payload.get("items") or [])
                    if isinstance(item, dict) and isinstance(item.get("id"), dict)
                ]
                video_ids = [vid for vid in video_ids if vid]
                if video_ids:
                    v_resp = await client.get(
                        f"{self._base_url}/videos",
                        params={
                            "part": "contentDetails,snippet",
                            "id": ",".join(video_ids[:25]),
                            "key": self._api_key,
                        },
                    )
                    if v_resp.is_success:
                        for v_item in (v_resp.json().get("items") or []):
                            vid = str(v_item.get("id") or "").strip()
                            if vid:
                                durations[vid] = parse_iso8601_duration_seconds(
                                    (v_item.get("contentDetails") or {}).get("duration")
                                )

        return parse_youtube_v3_search_response(
            payload,
            durations_by_video_id=durations,
            treat_as_podcast=treat_as_podcast,
        )

    async def get_video_metadata(self, video_id: str) -> YouTubeMetadataItem | None:
        if not self._api_key:
            return None

        import httpx

        clean_id = validate_safe_identifier(video_id.removeprefix("ytm:").removeprefix("yt:"), "video_id")
        async with httpx.AsyncClient(timeout=self._timeout_seconds) as client:
            resp = await client.get(
                f"{self._base_url}/videos",
                params={
                    "part": "snippet,contentDetails",
                    "id": clean_id,
                    "key": self._api_key,
                },
            )
            resp.raise_for_status()
            items = parse_youtube_v3_search_response(resp.json())
            return items[0] if items else None
