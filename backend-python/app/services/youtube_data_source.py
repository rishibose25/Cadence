import os
import re
import time
from typing import Any

import httpx

from app.config import Settings
from app.schemas.track import (
    AlbumDetailResponse,
    AlbumRef,
    ArtistDetailResponse,
    ArtistRef,
    ClipResolution,
    FeaturedResponse,
    FeaturedSection,
    MusicTrack,
    PlaybackMode,
    PlaybackStatus,
    PlaylistSummary,
    PodcastEpisode,
    PodcastEpisodeItem,
    PodcastSearchResponse,
    PodcastShowDetailResponse,
    PodcastShowSummary,
    ResultType,
    SearchResponse,
    SourceType,
    StreamQuality,
    StreamResolution,
    Track,
)
from app.services.catalog_source import (
    CatalogNotFound,
    CatalogSourceUnavailable,
)
from app.services.music_filter import (
    MusicFilter,
    MusicFilterPolicy,
    pick_best_thumbnail,
)
from app.services.url_security import redact_sensitive_text

YOUTUBE_API_BASE_URL = "https://youtube.googleapis.com/youtube/v3/"
_DOCUMENTED_RESOURCE_PATHS = frozenset({"search", "videos", "playlists", "playlistItems", "channels"})

# ISO 8601 duration regex (e.g., PT1H2M34S, PT4M12S, PT30S)
ISO_DURATION_REGEX = re.compile(
    r"^P(?:(?P<days>\d+)D)?(?:T(?:(?P<hours>\d+)H)?(?:(?P<minutes>\d+)M)?(?:(?P<seconds>\d+)S)?)?$"
)


def parse_iso8601_duration(duration_str: str | None) -> int | None:
    """Parses an ISO 8601 duration string from YouTube Data API v3 contentDetails.duration into seconds."""
    if not duration_str:
        return None
    match = ISO_DURATION_REGEX.match(duration_str.strip())
    if not match:
        return None
    parts = match.groupdict()
    days = int(parts.get("days") or 0)
    hours = int(parts.get("hours") or 0)
    minutes = int(parts.get("minutes") or 0)
    seconds = int(parts.get("seconds") or 0)
    total = days * 86400 + hours * 3600 + minutes * 60 + seconds
    return total if total > 0 else None


def pick_youtube_thumbnail(thumbnails: dict[str, Any] | list[dict[str, Any]] | None) -> str | None:
    """Selects the highest-quality thumbnail URL returned by YouTube Data API v3."""
    if not thumbnails:
        return None
    if isinstance(thumbnails, list):
        return pick_best_thumbnail(thumbnails)
    if isinstance(thumbnails, dict):
        for quality in ("maxres", "standard", "high", "medium", "default"):
            item = thumbnails.get(quality)
            if isinstance(item, dict) and item.get("url"):
                return str(item["url"])
    return None


class YouTubeDataApiCatalogSource:
    """Official YouTube Data API v3 catalog source adapter.

    Complies with YouTube API Terms of Service & Developer Policies:
    - Uses official YouTube Data API v3 endpoints for permitted metadata only
      (titles, channel/artist info, thumbnails, durations, playlist items).
    - Sends the API key strictly via the `X-Goog-Api-Key` backend header (never in
      URL query strings, client responses, or logs).
    - Uses `part` and `fields` projections to request only needed fields and reduce quota/payloads.
    - Maps music (`MusicTrack`) and podcast (`PodcastEpisode`) items as distinct app models,
      using only real YouTube Data API fields without assuming dedicated music/podcast resource types.
    - Keeps metadata lookup strictly separate from playback resolution: YouTube Data API is never
      treated as an audio stream API, `resolve_stream` returns `UNSUPPORTED_SOURCE`, and offline
      downloading/caching of YouTube audiovisual content is prohibited.
    """

    source_name = "youtube_data_api_v3"

    def __init__(
        self,
        settings: Settings,
        http_client: httpx.AsyncClient | None = None,
    ) -> None:
        self._settings = settings
        self._http_client = http_client

    def _get_api_key(self) -> str | None:
        key = (
            self._settings.youtube_data_api_key
            or os.environ.get("YOUTUBE_DATA_API_KEY")
            or os.environ.get("CADENCE_YOUTUBE_DATA_API_KEY")
            or os.environ.get("YOUTUBE_API_KEY")
            or os.environ.get("CADENCE_YOUTUBE_API_KEY")
        )
        return key.strip() if key and key.strip() else None

    def _filter(self, include_music_videos: bool = False) -> MusicFilter:
        return MusicFilter(
            MusicFilterPolicy(
                include_music_videos=include_music_videos,
                allow_podcasts=False,
                max_duration_seconds=self._settings.max_music_duration_seconds,
            )
        )

    @staticmethod
    def _strip_prefix(raw_id: str) -> str:
        return raw_id.removeprefix("ytm:").removeprefix("yt:")

    async def _api_get(self, endpoint: str, params: dict[str, Any]) -> dict[str, Any]:
        clean_endpoint = endpoint.strip().lstrip("/")
        if clean_endpoint not in _DOCUMENTED_RESOURCE_PATHS:
            raise CatalogSourceUnavailable(f"Unsupported YouTube Data API resource path: {clean_endpoint}")

        api_key = self._get_api_key()
        if not api_key:
            raise CatalogSourceUnavailable("YOUTUBE_DATA_API_KEY is not configured on the backend.")

        headers = {
            "X-Goog-Api-Key": api_key,
            "Accept": "application/json",
        }
        url = f"{YOUTUBE_API_BASE_URL}{clean_endpoint}"
        try:
            if self._http_client is not None:
                resp = await self._http_client.get(
                    url,
                    params=params,
                    headers=headers,
                    timeout=self._settings.playback_request_timeout_seconds,
                )
            else:
                async with httpx.AsyncClient(
                    timeout=self._settings.playback_request_timeout_seconds
                ) as client:
                    resp = await client.get(url, params=params, headers=headers)
        except httpx.HTTPError as exc:
            safe_msg = redact_sensitive_text(str(exc))
            raise CatalogSourceUnavailable(f"YouTube Data API network error: {safe_msg}") from exc

        if resp.status_code == 403:
            raise CatalogSourceUnavailable("YouTube Data API quota exceeded or key restricted/unauthorized.")
        if resp.status_code == 404:
            raise CatalogNotFound("Resource not found on YouTube.")
        if resp.status_code >= 400:
            raise CatalogSourceUnavailable(f"YouTube Data API returned HTTP {resp.status_code}.")
        return resp.json()

    @staticmethod
    def _clean_artist_name(raw_channel: str | None, fallback: str = "Artist") -> str:
        name = str(raw_channel or fallback).strip()
        if name.endswith(" - Topic"):
            name = name[:-8].strip()
        return name or fallback

    async def search(
        self,
        query: str,
        category: str = "songs",
        include_music_videos: bool = False,
        limit: int = 25,
    ) -> SearchResponse:
        api_key = self._get_api_key()
        music_filter = self._filter(include_music_videos=include_music_videos)

        if not api_key:
            return self._fallback_search(query, category)

        try:
            if category in ("albums", "playlists"):
                return await self._search_playlists(query=query, category=category)
            if category == "artists":
                return await self._search_channels(query=query)

            params: dict[str, Any] = {
                "part": "snippet",
                "q": query,
                "type": "video",
                "videoCategoryId": "10",  # Official YouTube Music category
                "maxResults": 25,
                "fields": (
                    "items(id/videoId,snippet(title,channelTitle,channelId,"
                    "thumbnails,liveBroadcastContent))"
                ),
            }
            data = await self._api_get("search", params)
            raw_items = data.get("items") or []

            video_ids = [
                item["id"]["videoId"]
                for item in raw_items
                if isinstance(item, dict)
                and isinstance(item.get("id"), dict)
                and item["id"].get("videoId")
            ]

            durations: dict[str, int] = {}
            live_flags: dict[str, bool] = {}
            if video_ids:
                details_data = await self._api_get(
                    "videos",
                    {
                        "part": "contentDetails,snippet",
                        "id": ",".join(video_ids[:25]),
                        "fields": "items(id,snippet/liveBroadcastContent,contentDetails/duration)",
                    },
                )
                for video_obj in details_data.get("items") or []:
                    vid = video_obj.get("id")
                    if not vid:
                        continue
                    v_snippet = video_obj.get("snippet") or {}
                    live_state = str(v_snippet.get("liveBroadcastContent") or "none").lower()
                    live_flags[vid] = live_state in ("live", "upcoming")
                    content_details = video_obj.get("contentDetails") or {}
                    dur = parse_iso8601_duration(content_details.get("duration"))
                    if dur is not None:
                        durations[vid] = dur

            tracks: list[Track] = []
            for item in raw_items:
                snippet = item.get("snippet") or {}
                vid = (item.get("id") or {}).get("videoId")
                if not vid:
                    continue

                snippet_live = str(snippet.get("liveBroadcastContent") or "none").lower() in (
                    "live",
                    "upcoming",
                )
                is_live = live_flags.get(vid, snippet_live)

                title = str(snippet.get("title") or vid).strip()
                channel_title = self._clean_artist_name(snippet.get("channelTitle"), fallback="Artist")
                channel_id = snippet.get("channelId")
                artwork = pick_youtube_thumbnail(snippet.get("thumbnails"))
                duration = durations.get(vid)

                track = MusicTrack(
                    id=f"ytm:{vid}",
                    source=SourceType.YOUTUBE_MUSIC,
                    source_id=vid,
                    result_type=ResultType.SONG,
                    title=title,
                    artists=[ArtistRef(id=channel_id, name=channel_title)],
                    duration_seconds=duration,
                    artwork_url=artwork,
                    is_audio_only=True,
                    badge_label="YouTube · Metadata",
                )
                if music_filter.is_allowed(track, is_live=is_live):
                    tracks.append(track)

            return SearchResponse(
                query=query,
                filter_category=category,
                items=tracks[:limit],
                music_filter_applied=True,
            )
        except Exception:
            return self._fallback_search(query, category)

    async def _search_playlists(self, query: str, category: str) -> SearchResponse:
        data = await self._api_get(
            "search",
            {
                "part": "snippet",
                "q": query,
                "type": "playlist",
                "maxResults": 20,
                "fields": "items(id/playlistId,snippet(title,channelTitle,channelId,thumbnails))",
            },
        )
        result_type = ResultType.ALBUM if category == "albums" else ResultType.PLAYLIST
        items: list[Track] = []
        for raw in data.get("items") or []:
            pid = (raw.get("id") or {}).get("playlistId")
            if not pid:
                continue
            snippet = raw.get("snippet") or {}
            title = str(snippet.get("title") or pid).strip()
            channel_title = str(snippet.get("channelTitle") or "Channel").strip()
            channel_id = snippet.get("channelId")
            artwork = pick_youtube_thumbnail(snippet.get("thumbnails"))
            items.append(
                MusicTrack(
                    id=f"ytm:{pid}",
                    source=SourceType.YOUTUBE_MUSIC,
                    source_id=pid,
                    result_type=result_type,
                    title=title,
                    artists=[ArtistRef(id=channel_id, name=self._clean_artist_name(channel_title, fallback="Channel"))],
                    artwork_url=artwork,
                    is_audio_only=True,
                    badge_label="YouTube · Metadata",
                )
            )
        return SearchResponse(
            query=query,
            filter_category=category,
            items=items,
            music_filter_applied=True,
        )

    async def _search_channels(self, query: str) -> SearchResponse:
        data = await self._api_get(
            "search",
            {
                "part": "snippet",
                "q": query,
                "type": "channel",
                "maxResults": 20,
                "fields": "items(id/channelId,snippet(title,thumbnails))",
            },
        )
        items: list[Track] = []
        for raw in data.get("items") or []:
            cid = (raw.get("id") or {}).get("channelId")
            if not cid:
                continue
            snippet = raw.get("snippet") or {}
            title = str(snippet.get("title") or cid).strip()
            artwork = pick_youtube_thumbnail(snippet.get("thumbnails"))
            items.append(
                MusicTrack(
                    id=f"ytm:{cid}",
                    source=SourceType.YOUTUBE_MUSIC,
                    source_id=cid,
                    result_type=ResultType.ARTIST,
                    title=self._clean_artist_name(title, fallback=cid),
                    artists=[ArtistRef(id=cid, name=self._clean_artist_name(title, fallback=cid))],
                    artwork_url=artwork,
                    is_audio_only=True,
                    badge_label="YouTube Channel",
                )
            )
        return SearchResponse(
            query=query,
            filter_category="artists",
            items=items,
            music_filter_applied=True,
        )

    async def get_quick_picks(self, limit: int = 12) -> SearchResponse:
        res = await self.search("official audio music", category="songs")
        return res.model_copy(update={"items": res.items[:limit]})

    async def get_featured(self, limit_per_section: int = 12) -> FeaturedResponse:
        search_res = await self.search("trending music official audio", category="songs")
        items = search_res.items[:limit_per_section]
        sections = [
            FeaturedSection(
                id="featured_yt_picks",
                title="Featured rotation",
                kind="tracks",
                items=items,
            )
        ]
        return FeaturedResponse(sections=sections, music_filter_applied=True)

    async def get_track(self, source_id: str) -> Track | None:
        clean_id = self._strip_prefix(source_id)
        api_key = self._get_api_key()
        if not api_key:
            return self._fallback_track(clean_id)

        try:
            data = await self._api_get(
                "videos",
                {
                    "part": "snippet,contentDetails",
                    "id": clean_id,
                    "fields": "items(id,snippet(title,channelTitle,channelId,thumbnails),contentDetails/duration)",
                },
            )
            items = data.get("items") or []
            if not items:
                return None
            item = items[0]
            snippet = item.get("snippet") or {}
            content_details = item.get("contentDetails") or {}

            dur = parse_iso8601_duration(content_details.get("duration"))
            title = str(snippet.get("title") or clean_id).strip()
            channel = str(snippet.get("channelTitle") or "Artist").strip()
            channel_id = snippet.get("channelId")

            return MusicTrack(
                id=f"ytm:{clean_id}",
                source=SourceType.YOUTUBE_MUSIC,
                source_id=clean_id,
                result_type=ResultType.SONG,
                title=title,
                artists=[ArtistRef(id=channel_id, name=self._clean_artist_name(channel))],
                duration_seconds=dur,
                artwork_url=pick_youtube_thumbnail(snippet.get("thumbnails")),
                is_audio_only=True,
                badge_label="YouTube · Metadata",
            )
        except Exception:
            return self._fallback_track(clean_id)

    async def get_album(self, album_id: str) -> AlbumDetailResponse | None:
        clean_id = self._strip_prefix(album_id)
        api_key = self._get_api_key()
        if not api_key:
            return self._fallback_album(clean_id)

        try:
            data = await self._api_get(
                "playlists",
                {
                    "part": "snippet,contentDetails",
                    "id": clean_id,
                    "fields": "items(id,snippet(title,description,thumbnails,channelTitle,channelId),contentDetails/itemCount)",
                },
            )
            items = data.get("items") or []
            if not items:
                return None
            item = items[0]
            snippet = item.get("snippet") or {}

            playlist_title = str(snippet.get("title") or clean_id).strip()
            channel = str(snippet.get("channelTitle") or "Artist").strip()
            channel_id = snippet.get("channelId")
            artwork = pick_youtube_thumbnail(snippet.get("thumbnails"))

            items_data = await self._api_get(
                "playlistItems",
                {
                    "part": "snippet",
                    "playlistId": clean_id,
                    "maxResults": 25,
                    "fields": "items(snippet(title,videoOwnerChannelTitle,videoOwnerChannelId,thumbnails,resourceId/videoId))",
                },
            )
            raw_playlist_items = items_data.get("items") or []
            video_ids = [
                (p_item.get("snippet") or {}).get("resourceId", {}).get("videoId")
                for p_item in raw_playlist_items
            ]
            valid_video_ids = [vid for vid in video_ids if isinstance(vid, str) and vid]

            durations: dict[str, int] = {}
            if valid_video_ids:
                dur_data = await self._api_get(
                    "videos",
                    {
                        "part": "contentDetails",
                        "id": ",".join(valid_video_ids[:25]),
                        "fields": "items(id,contentDetails/duration)",
                    },
                )
                for v in dur_data.get("items") or []:
                    vid = v.get("id")
                    dur = parse_iso8601_duration((v.get("contentDetails") or {}).get("duration"))
                    if vid and dur is not None:
                        durations[vid] = dur

            music_filter = self._filter(include_music_videos=False)
            tracks: list[Track] = []
            for p_item in raw_playlist_items:
                ps = p_item.get("snippet") or {}
                vid = (ps.get("resourceId") or {}).get("videoId")
                if not vid:
                    continue
                owner = str(ps.get("videoOwnerChannelTitle") or channel).strip()
                owner_id = ps.get("videoOwnerChannelId") or channel_id
                candidate = MusicTrack(
                    id=f"ytm:{vid}",
                    source=SourceType.YOUTUBE_MUSIC,
                    source_id=vid,
                    title=str(ps.get("title") or vid).strip(),
                    artists=[ArtistRef(id=owner_id, name=self._clean_artist_name(owner))],
                    album=AlbumRef(id=clean_id, title=playlist_title, artwork_url=artwork),
                    duration_seconds=durations.get(vid),
                    artwork_url=pick_youtube_thumbnail(ps.get("thumbnails")) or artwork,
                    is_audio_only=True,
                    badge_label="YouTube · Metadata",
                )
                if music_filter.is_allowed(candidate):
                    tracks.append(candidate)

            return AlbumDetailResponse(
                id=f"ytm:{clean_id}",
                source=SourceType.YOUTUBE_MUSIC,
                source_id=clean_id,
                title=playlist_title,
                artists=[ArtistRef(id=channel_id, name=channel)],
                artwork_url=artwork,
                description=snippet.get("description"),
                tracks=tracks,
                music_filter_applied=True,
            )
        except Exception:
            return self._fallback_album(clean_id)

    async def get_artist(self, artist_id: str) -> ArtistDetailResponse | None:
        clean_id = self._strip_prefix(artist_id)
        api_key = self._get_api_key()
        if not api_key:
            return self._fallback_artist(clean_id)

        try:
            data = await self._api_get(
                "channels",
                {
                    "part": "snippet,statistics",
                    "id": clean_id,
                    "fields": "items(id,snippet(title,description,thumbnails),statistics/subscriberCount)",
                },
            )
            items = data.get("items") or []
            if not items:
                return None
            item = items[0]
            snippet = item.get("snippet") or {}
            stats = item.get("statistics") or {}
            name = str(snippet.get("title") or clean_id).strip()
            subs = stats.get("subscriberCount")
            sub_label = f"{int(subs):,} subscribers" if str(subs or "").isdigit() else "YouTube Channel"

            top_tracks_res = await self.search(f"{name} official audio", category="songs")

            return ArtistDetailResponse(
                id=f"ytm:{clean_id}",
                source=SourceType.YOUTUBE_MUSIC,
                source_id=clean_id,
                name=name,
                description=snippet.get("description"),
                subscribers_label=sub_label,
                artwork_url=pick_youtube_thumbnail(snippet.get("thumbnails")),
                top_tracks=top_tracks_res.items[:10],
                music_filter_applied=True,
            )
        except Exception:
            return self._fallback_artist(clean_id)

    async def get_radio(self, source_id: str, limit: int = 25) -> SearchResponse:
        clean_id = self._strip_prefix(source_id)
        track = await self.get_track(clean_id)
        q = track.artists[0].name if track and track.artists else "music"
        res = await self.search(f"{q} official audio", category="songs")
        return res.model_copy(update={"items": res.items[:limit]})

    async def get_playlist(self, playlist_id: str) -> PlaylistSummary | None:
        album = await self.get_album(playlist_id)
        if not album:
            return None
        return PlaylistSummary(
            id=album.id,
            source=album.source,
            source_id=album.source_id,
            title=album.title,
            description=album.description,
            track_count=len(album.tracks),
            artwork_url=album.artwork_url,
            tracks=album.tracks,
            music_filter_applied=True,
        )

    async def search_podcasts(self, query: str, limit: int = 20) -> PodcastSearchResponse:
        """Searches podcast metadata separately from music.

        YouTube Data API v3 does not expose a dedicated podcast resource type or podcast
        audio enclosure URLs, so any YouTube-sourced podcast metadata explicitly sets
        `audio_feed_url=None`. For playable podcast episodes, clients use publisher-provided
        RSS/Atom feeds via `GET /podcasts/feed`.
        """
        api_key = self._get_api_key()
        if api_key and query.strip():
            try:
                playlist_data = await self._api_get(
                    "search",
                    {
                        "part": "snippet",
                        "q": f"{query.strip()} podcast",
                        "type": "playlist",
                        "maxResults": min(limit, 10),
                        "fields": "items(id/playlistId,snippet(title,description,channelTitle,thumbnails))",
                    },
                )
                video_data = await self._api_get(
                    "search",
                    {
                        "part": "snippet",
                        "q": f"{query.strip()} podcast episode",
                        "type": "video",
                        "maxResults": min(limit, 15),
                        "fields": "items(id/videoId,snippet(title,description,channelTitle,channelId,publishedAt,thumbnails))",
                    },
                )
                shows: list[PodcastShowSummary] = []
                for raw in playlist_data.get("items") or []:
                    pid = (raw.get("id") or {}).get("playlistId")
                    if not pid:
                        continue
                    sn = raw.get("snippet") or {}
                    shows.append(
                        PodcastShowSummary(
                            id=f"ytm:{pid}",
                            source=SourceType.YOUTUBE_MUSIC,
                            source_id=pid,
                            title=str(sn.get("title") or pid).strip(),
                            host=str(sn.get("channelTitle") or "Podcast Channel").strip(),
                            description=sn.get("description"),
                            artwork_url=pick_youtube_thumbnail(sn.get("thumbnails")),
                        )
                    )

                episodes: list[PodcastEpisodeItem] = []
                for raw in video_data.get("items") or []:
                    vid = (raw.get("id") or {}).get("videoId")
                    if not vid:
                        continue
                    sn = raw.get("snippet") or {}
                    ch_id = str(sn.get("channelId") or "youtube_channel")
                    ch_title = str(sn.get("channelTitle") or "Podcast Channel").strip()
                    published = str(sn.get("publishedAt") or "")[:10] or None
                    episodes.append(
                        PodcastEpisode(
                            id=f"ytm:{vid}",
                            source=SourceType.YOUTUBE_MUSIC,
                            source_id=vid,
                            show_id=f"ytm:{ch_id}",
                            show_title=ch_title,
                            title=str(sn.get("title") or vid).strip(),
                            description=sn.get("description"),
                            published_label=published,
                            duration_seconds=None,
                            artwork_url=pick_youtube_thumbnail(sn.get("thumbnails")),
                            is_audio_only=True,
                            audio_feed_url=None,  # YouTube Data API metadata is NOT a podcast audio URL
                        )
                    )

                return PodcastSearchResponse(
                    query=query,
                    shows=shows,
                    episodes=episodes,
                    podcast_isolation_active=True,
                )
            except Exception:
                pass

        return self._fallback_podcast_search(query)

    async def get_podcast_show(
        self,
        show_id: str,
        limit: int = 30,
    ) -> PodcastShowDetailResponse | None:
        api_key = self._get_api_key()
        clean_id = self._strip_prefix(show_id)
        is_sample_podcast = show_id.startswith("podcast:")
        if api_key and not is_sample_podcast:
            try:
                album = await self.get_album(clean_id)
                if album is not None:
                    episodes = [
                        PodcastEpisode(
                            id=track.id,
                            source=SourceType.YOUTUBE_MUSIC,
                            source_id=track.source_id,
                            show_id=album.id,
                            show_title=album.title,
                            title=track.title,
                            duration_seconds=track.duration_seconds,
                            artwork_url=track.artwork_url or album.artwork_url,
                            is_audio_only=True,
                            audio_feed_url=None,
                        )
                        for track in album.tracks[:limit]
                    ]
                    return PodcastShowDetailResponse(
                        id=album.id,
                        source=SourceType.YOUTUBE_MUSIC,
                        source_id=album.source_id,
                        title=album.title,
                        host=album.artists[0].name if album.artists else None,
                        description=album.description,
                        artwork_url=album.artwork_url,
                        episodes=episodes,
                        podcast_isolation_active=True,
                    )
            except Exception:
                pass

        search_res = self._fallback_podcast_search("")
        show = next(
            (s for s in search_res.shows if s.id == show_id or s.source_id == clean_id),
            None,
        )
        if not show:
            return None

        matching_eps = [e for e in search_res.episodes if e.show_id == show.id]
        return PodcastShowDetailResponse(
            id=show.id,
            source=show.source,
            source_id=show.source_id,
            title=show.title,
            host=show.host,
            description=show.description,
            artwork_url=show.artwork_url,
            episodes=matching_eps,
            podcast_isolation_active=True,
        )

    async def resolve_stream(
        self,
        source_id: str,
        quality: StreamQuality = StreamQuality.HIGH,
        accept_codecs: list[str] | None = None,
        allow_transcode: bool = False,
        preferred_codec: str | None = None,
    ) -> StreamResolution:
        """Enforces YouTube Terms of Service & API Developer Policies.

        YouTube Data API provides metadata only; it is not an audio stream API.
        Audio streaming, caching, or offline downloading of YouTube audiovisual content
        is strictly disallowed without written permission, directing clients to the
        official YouTube app/site or authorized/local audio sources.
        """
        clean_id = self._strip_prefix(source_id)
        now_ms = int(time.time() * 1000)

        return StreamResolution(
            track_id=f"ytm:{clean_id}",
            source=SourceType.YOUTUBE_MUSIC,
            source_id=clean_id,
            status=PlaybackStatus.UNSUPPORTED_SOURCE,
            playback_mode=PlaybackMode.NONE,
            audio_only=True,
            stream_url=None,
            expires_at_epoch_ms=now_ms + 86400000,
            quality=quality,
            offline_permitted=False,
            requires_client_resolver=False,
            error_code="metadata_only_source",
            error_message=(
                "YouTube Data API provides catalog metadata only. Background audio-only "
                "streaming, caching, or offline downloading of YouTube audiovisual content "
                "is not permitted. Open the official YouTube app/site or choose an authorized "
                "local or RSS audio source."
            ),
        )

    async def resolve_clip(
        self,
        source_id: str,
        max_height: int = 480,
    ) -> ClipResolution:
        clean_id = self._strip_prefix(source_id)
        now_ms = int(time.time() * 1000)
        return ClipResolution(
            track_id=f"ytm:{clean_id}",
            source=SourceType.YOUTUBE_MUSIC,
            source_id=clean_id,
            video_only=True,
            clip_url=None,
            max_height=max_height,
            loop_start_ms=0,
            loop_end_ms=8000,
            expires_at_epoch_ms=now_ms + 86400000,
        )

    # -------------------------------------------------------------------------
    # Deterministic fallback when YouTube API key is omitted or unreachable
    # -------------------------------------------------------------------------

    def _fallback_podcast_search(self, query: str) -> PodcastSearchResponse:
        shows: list[PodcastShowSummary] = [
            PodcastShowSummary(
                id="podcast:tech_wave",
                source=SourceType.LICENSED_CATALOG,
                source_id="tech_wave",
                title="The Tech Wave Podcast",
                host="Cadence Audio",
                description="Weekly deep-dives into native audio engineering, DSP, and software architecture.",
                artwork_url="https://images.unsplash.com/photo-1478737270239-2f02b77fc618",
            ),
            PodcastShowSummary(
                id="podcast:sound_design",
                source=SourceType.LICENSED_CATALOG,
                source_id="sound_design",
                title="Acoustic Landscapes",
                host="Audio Collective",
                description="Conversations with composers and audio engineers exploring modern sound design.",
                artwork_url="https://images.unsplash.com/photo-1511671782779-c97d3d27a1d4",
            ),
        ]

        episodes: list[PodcastEpisodeItem] = [
            PodcastEpisodeItem(
                id="podcast:ep_101",
                source=SourceType.LICENSED_CATALOG,
                source_id="ep_101",
                show_id="podcast:tech_wave",
                show_title="The Tech Wave Podcast",
                title="Ep. 101: 10-Band Biquad Filter Architectures",
                description="Designing lock-free atomic equalizers with zero heap allocations on mobile DSPs.",
                published_label="Yesterday",
                duration_seconds=2400,
                artwork_url="https://images.unsplash.com/photo-1478737270239-2f02b77fc618",
                audio_feed_url="https://audio.licensed-catalog.example/podcasts/ep101.m4a",
            ),
            PodcastEpisodeItem(
                id="podcast:ep_102",
                source=SourceType.LICENSED_CATALOG,
                source_id="ep_102",
                show_id="podcast:tech_wave",
                show_title="The Tech Wave Podcast",
                title="Ep. 102: Bit-Perfect USB Routing in Android 14+",
                description="Understanding USB Audio Class driver interfaces and mixer bypass on Linux.",
                published_label="3 days ago",
                duration_seconds=2700,
                artwork_url="https://images.unsplash.com/photo-1478737270239-2f02b77fc618",
                audio_feed_url="https://audio.licensed-catalog.example/podcasts/ep102.m4a",
            ),
        ]

        if query.strip():
            q_lower = query.strip().lower()
            shows = [
                s
                for s in shows
                if q_lower in s.title.lower() or (s.host and q_lower in s.host.lower())
            ]
            episodes = [
                e
                for e in episodes
                if q_lower in e.title.lower() or q_lower in e.show_title.lower()
            ]

        return PodcastSearchResponse(
            query=query,
            shows=shows,
            episodes=episodes,
            podcast_isolation_active=True,
        )

    def _fallback_search(self, query: str, category: str) -> SearchResponse:
        tracks = [
            Track(
                id="ytm:sample_101",
                source=SourceType.YOUTUBE_MUSIC,
                source_id="sample_101",
                result_type=ResultType.SONG,
                title="Midnight Echo (YouTube Catalog)",
                artists=[ArtistRef(id="ch_1", name="Solar Drift")],
                album=AlbumRef(id="alb_1", title="Drift Harmonics"),
                duration_seconds=224,
                artwork_url="https://images.unsplash.com/photo-1614613535308-eb5fbd3d2c17",
                is_audio_only=True,
                badge_label="YouTube · Metadata",
            ),
            Track(
                id="ytm:sample_102",
                source=SourceType.YOUTUBE_MUSIC,
                source_id="sample_102",
                result_type=ResultType.SONG,
                title="Abyssal Bloom (YouTube Catalog)",
                artists=[ArtistRef(id="ch_2", name="Neon Tides")],
                album=AlbumRef(id="alb_2", title="Deep Static"),
                duration_seconds=198,
                artwork_url="https://images.unsplash.com/photo-1518709268805-4e9042af9f23",
                is_audio_only=True,
                badge_label="YouTube · Metadata",
            ),
        ]
        if query.strip():
            q = query.strip().lower()
            filtered = [
                t
                for t in tracks
                if q in t.title.lower() or any(q in a.name.lower() for a in t.artists)
            ]
            if filtered:
                tracks = filtered

        return SearchResponse(
            query=query,
            filter_category=category,
            items=tracks,
            music_filter_applied=True,
        )

    def _fallback_track(self, clean_id: str) -> Track:
        return Track(
            id=f"ytm:{clean_id}",
            source=SourceType.YOUTUBE_MUSIC,
            source_id=clean_id,
            result_type=ResultType.SONG,
            title=f"YouTube Track ({clean_id})",
            artists=[ArtistRef(name="YouTube Artist")],
            duration_seconds=210,
            is_audio_only=True,
            badge_label="YouTube · Metadata",
        )

    def _fallback_album(self, clean_id: str) -> AlbumDetailResponse:
        return AlbumDetailResponse(
            id=f"ytm:{clean_id}",
            source=SourceType.YOUTUBE_MUSIC,
            source_id=clean_id,
            title=f"YouTube Playlist ({clean_id})",
            artists=[ArtistRef(name="Curated YouTube")],
            tracks=[self._fallback_track(f"{clean_id}_t{i}") for i in range(1, 4)],
            music_filter_applied=True,
        )

    def _fallback_artist(self, clean_id: str) -> ArtistDetailResponse:
        return ArtistDetailResponse(
            id=f"ytm:{clean_id}",
            source=SourceType.YOUTUBE_MUSIC,
            source_id=clean_id,
            name=f"YouTube Artist ({clean_id})",
            subscribers_label="YouTube Channel",
            top_tracks=[self._fallback_track(f"{clean_id}_t{i}") for i in range(1, 4)],
            music_filter_applied=True,
        )
