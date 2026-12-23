import asyncio
import time
from typing import Any, Protocol

from app.config import Settings
from app.schemas.track import (
    AlbumDetailResponse,
    AlbumRef,
    ArtistDetailResponse,
    ArtistRef,
    ClipResolution,
    FeaturedResponse,
    FeaturedSection,
    PlaybackMode,
    PlaybackStatus,
    PlaylistSummary,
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
    StreamResolutionError,
)
from app.services.ffmpeg_transcoder import (
    is_codec_accepted,
    normalize_codec_name,
    select_transcode_target,
)
from app.services.music_filter import (
    MusicFilter,
    MusicFilterPolicy,
    parse_duration_seconds,
    pick_best_thumbnail,
)


class YTMusicClientProtocol(Protocol):
    """Subset of ytmusicapi.YTMusic used by YouTubeMusicCatalogSource."""

    def search(self, query: str, filter: str | None = None, limit: int = 20) -> list[dict[str, Any]]: ...
    def get_home(self, limit: int = 6) -> list[dict[str, Any]]: ...
    def get_song(self, videoId: str) -> dict[str, Any]: ...
    def get_album(self, browseId: str) -> dict[str, Any]: ...
    def get_artist(self, channelId: str) -> dict[str, Any]: ...
    def get_playlist(self, playlistId: str, limit: int = 100) -> dict[str, Any]: ...
    def get_watch_playlist(self, videoId: str, limit: int = 25) -> dict[str, Any]: ...
    def get_podcast(self, playlistId: str, limit: int = 100) -> dict[str, Any]: ...


_QUALITY_BITRATE_CAP_KBPS = {
    StreamQuality.LOW: 72,
    StreamQuality.NORMAL: 136,
    StreamQuality.HIGH: 200,
    StreamQuality.BEST: 1000,
}


class YouTubeMusicCatalogSource:
    """Async adapter over ytmusicapi enforcing MusicFilter on every list response."""

    source_name = "youtube_music"

    def __init__(
        self,
        settings: Settings,
        client: YTMusicClientProtocol | None = None,
    ) -> None:
        self._settings = settings
        self._client = client

    def _get_client(self) -> YTMusicClientProtocol:
        if self._client is not None:
            return self._client
        try:
            from ytmusicapi import YTMusic

            self._client = YTMusic()
            return self._client
        except Exception as exc:
            raise CatalogSourceUnavailable(f"Failed to initialize YTMusic client: {exc}") from exc

    def _filter(self, include_music_videos: bool = False) -> MusicFilter:
        return MusicFilter(
            MusicFilterPolicy(
                include_music_videos=include_music_videos,
                allow_podcasts=False,
                max_duration_seconds=self._settings.max_music_duration_seconds,
            )
        )

    def _podcast_filter(self) -> MusicFilter:
        return MusicFilter(
            MusicFilterPolicy(
                include_music_videos=False,
                allow_podcasts=True,
                only_podcasts=True,
                max_duration_seconds=self._settings.max_music_duration_seconds,
                podcast_max_duration_seconds=36000,
            )
        )

    @staticmethod
    def _strip_prefix(raw_id: str) -> str:
        return raw_id.removeprefix("ytm:")

    async def _call_ytm(self, fn: Any, *args: Any, **kwargs: Any) -> Any:
        try:
            return await asyncio.to_thread(fn, *args, **kwargs)
        except Exception as exc:
            raise CatalogSourceUnavailable(f"YouTube Music request failed: {exc}") from exc

    async def search(
        self,
        query: str,
        category: str = "songs",
        include_music_videos: bool = False,
    ) -> SearchResponse:
        client = self._get_client()
        music_filter = self._filter(include_music_videos=include_music_videos)

        ytm_filter = category if category in ("songs", "albums", "artists", "playlists") else "songs"
        raw_results = await self._call_ytm(client.search, query, filter=ytm_filter, limit=25)

        default_type = {
            "songs": ResultType.SONG,
            "albums": ResultType.ALBUM,
            "artists": ResultType.ARTIST,
            "playlists": ResultType.PLAYLIST,
        }.get(ytm_filter, ResultType.SONG)

        combined: list[dict[str, Any]] = list(raw_results or [])
        if include_music_videos and ytm_filter == "songs":
            video_results = await self._call_ytm(client.search, query, filter="videos", limit=15)
            combined.extend(video_results or [])

        items: list[Track] = []
        seen_ids: set[str] = set()
        for raw_item in combined:
            normalized = music_filter.normalize_ytm_item(
                raw_item,
                default_result_type=default_type,
                category=ytm_filter,
            )
            if normalized and normalized.id not in seen_ids:
                seen_ids.add(normalized.id)
                items.append(normalized)

        return music_filter.apply_to_search(
            SearchResponse(
                query=query,
                filter_category=ytm_filter,
                items=items,
                music_filter_applied=True,
            )
        )

    async def get_quick_picks(self, limit: int = 12) -> SearchResponse:
        client = self._get_client()
        music_filter = self._filter(include_music_videos=False)
        sections = await self._call_ytm(client.get_home, limit=6)

        items: list[Track] = []
        seen: set[str] = set()
        for section in sections or []:
            for raw_item in section.get("contents") or []:
                if len(items) >= limit:
                    break
                normalized = music_filter.normalize_ytm_item(raw_item, default_result_type=ResultType.SONG)
                if normalized and normalized.result_type == ResultType.SONG and normalized.id not in seen:
                    seen.add(normalized.id)
                    items.append(normalized)
            if len(items) >= limit:
                break

        return music_filter.apply_to_search(
            SearchResponse(
                query="",
                filter_category="quick_picks",
                items=items,
                music_filter_applied=True,
            )
        )

    async def get_featured(self, limit_per_section: int = 12) -> FeaturedResponse:
        client = self._get_client()
        music_filter = self._filter(include_music_videos=False)
        raw_sections = await self._call_ytm(client.get_home, limit=8)

        featured_sections: list[FeaturedSection] = []
        for idx, section in enumerate(raw_sections or []):
            if not isinstance(section, dict):
                continue
            title = str(section.get("title") or "").strip()
            contents = section.get("contents") or []
            if not title or not isinstance(contents, list):
                continue

            filtered_items: list[Track] = []
            seen_ids: set[str] = set()
            for raw_item in contents:
                if len(filtered_items) >= limit_per_section:
                    break
                if not isinstance(raw_item, dict):
                    continue
                if raw_item.get("playlistId") and not raw_item.get("videoId"):
                    inferred = ResultType.PLAYLIST
                elif str(raw_item.get("browseId") or "").startswith("MPRE"):
                    inferred = ResultType.ALBUM
                else:
                    inferred = ResultType.SONG

                normalized = music_filter.normalize_ytm_item(
                    raw_item,
                    default_result_type=inferred,
                )
                if normalized is not None and normalized.id not in seen_ids:
                    seen_ids.add(normalized.id)
                    filtered_items.append(normalized)

            filtered_items = music_filter.filter_tracks(filtered_items)
            if not filtered_items:
                continue

            kinds = {item.result_type for item in filtered_items}
            if kinds == {ResultType.ALBUM}:
                section_kind = "albums"
            elif kinds == {ResultType.PLAYLIST}:
                section_kind = "playlists"
            elif ResultType.PLAYLIST in kinds and ResultType.SONG not in kinds:
                section_kind = "playlists"
            else:
                section_kind = "tracks"

            section_id = f"featured_{idx}_{title.lower().replace(' ', '_')}"
            featured_sections.append(
                FeaturedSection(
                    id=section_id,
                    title=title,
                    kind=section_kind,
                    items=filtered_items,
                )
            )

        return FeaturedResponse(
            sections=featured_sections,
            music_filter_applied=True,
        )

    async def get_track(self, source_id: str) -> Track | None:
        clean_id = self._strip_prefix(source_id)
        client = self._get_client()
        music_filter = self._filter(include_music_videos=False)
        raw = await self._call_ytm(client.get_song, clean_id)
        if not isinstance(raw, dict):
            return None

        details = raw.get("videoDetails") or {}
        if not details:
            return None

        music_video_type = str(details.get("musicVideoType") or "")
        result_type = (
            ResultType.VIDEO
            if music_video_type in ("MUSIC_VIDEO_TYPE_OMV", "MUSIC_VIDEO_TYPE_UGC")
            else ResultType.SONG
        )
        duration_val = details.get("lengthSeconds")
        duration_seconds = int(duration_val) if str(duration_val or "").isdigit() else None
        is_live = bool(details.get("isLiveContent", False))
        thumbnails = (details.get("thumbnail") or {}).get("thumbnails")

        track = Track(
            id=f"ytm:{clean_id}",
            source=SourceType.YOUTUBE_MUSIC,
            source_id=str(details.get("videoId") or clean_id),
            result_type=result_type,
            title=str(details.get("title") or "").strip() or clean_id,
            artists=(
                [ArtistRef(id=details.get("channelId"), name=str(details["author"]))]
                if details.get("author")
                else []
            ),
            duration_seconds=duration_seconds,
            artwork_url=pick_best_thumbnail(thumbnails),
            is_audio_only=True,
            metadata_only=True,
            badge_label="Metadata only · YouTube" if result_type != ResultType.VIDEO else "Video · YouTube",
            official_watch_url=f"https://www.youtube.com/watch?v={clean_id}",
        )
        if not music_filter.is_allowed(track, is_live=is_live):
            return None
        return track

    async def get_album(self, album_id: str) -> AlbumDetailResponse | None:
        clean_id = self._strip_prefix(album_id)
        client = self._get_client()
        music_filter = self._filter(include_music_videos=False)
        raw = await self._call_ytm(client.get_album, clean_id)
        if not isinstance(raw, dict) or not raw.get("title"):
            return None

        album_title = str(raw["title"]).strip()
        year = int(raw["year"]) if str(raw.get("year") or "").isdigit() else None
        artwork_url = pick_best_thumbnail(raw.get("thumbnails"))
        artists = [
            ArtistRef(id=a.get("id"), name=str(a["name"]))
            for a in (raw.get("artists") or [])
            if isinstance(a, dict) and a.get("name")
        ]

        tracks: list[Track] = []
        for item in raw.get("tracks") or []:
            enriched = dict(item)
            enriched.setdefault("album", {"id": clean_id, "name": album_title})
            enriched.setdefault("thumbnails", raw.get("thumbnails"))
            enriched.setdefault("resultType", "song")
            track = music_filter.normalize_ytm_item(enriched, default_result_type=ResultType.SONG)
            if track is not None:
                tracks.append(track)

        other_versions = [
            AlbumRef(
                id=v.get("browseId"),
                title=str(v.get("title") or "").strip(),
                year=int(v["year"]) if str(v.get("year") or "").isdigit() else None,
                artwork_url=pick_best_thumbnail(v.get("thumbnails")),
            )
            for v in (raw.get("other_versions") or [])
            if isinstance(v, dict) and v.get("title")
        ]

        return AlbumDetailResponse(
            id=f"ytm:{clean_id}",
            source=SourceType.YOUTUBE_MUSIC,
            source_id=clean_id,
            title=album_title,
            artists=artists,
            year=year,
            artwork_url=artwork_url,
            description=raw.get("description"),
            tracks=music_filter.filter_tracks(tracks),
            other_versions=other_versions,
            music_filter_applied=True,
        )

    async def get_artist(self, artist_id: str) -> ArtistDetailResponse | None:
        clean_id = self._strip_prefix(artist_id)
        client = self._get_client()
        music_filter = self._filter(include_music_videos=False)
        raw = await self._call_ytm(client.get_artist, clean_id)
        if not isinstance(raw, dict) or not raw.get("name"):
            return None

        top_tracks: list[Track] = []
        songs_section = (raw.get("songs") or {}).get("results") or []
        for item in songs_section:
            track = music_filter.normalize_ytm_item(item, default_result_type=ResultType.SONG)
            if track is not None:
                top_tracks.append(track)

        albums: list[AlbumRef] = []
        for alb in (raw.get("albums") or {}).get("results") or []:
            if isinstance(alb, dict) and alb.get("title"):
                albums.append(
                    AlbumRef(
                        id=alb.get("browseId"),
                        title=str(alb["title"]).strip(),
                        year=int(alb["year"]) if str(alb.get("year") or "").isdigit() else None,
                        artwork_url=pick_best_thumbnail(alb.get("thumbnails")),
                    )
                )

        related: list[ArtistRef] = []
        for rel in (raw.get("related") or {}).get("results") or []:
            if isinstance(rel, dict) and rel.get("title"):
                related.append(ArtistRef(id=rel.get("browseId"), name=str(rel["title"]).strip()))

        return ArtistDetailResponse(
            id=f"ytm:{clean_id}",
            source=SourceType.YOUTUBE_MUSIC,
            source_id=clean_id,
            name=str(raw["name"]).strip(),
            description=raw.get("description"),
            subscribers_label=raw.get("subscribers"),
            artwork_url=pick_best_thumbnail(raw.get("thumbnails")),
            top_tracks=music_filter.filter_tracks(top_tracks),
            albums=albums,
            related_artists=related,
            music_filter_applied=True,
        )

    async def get_radio(self, source_id: str, limit: int = 25) -> SearchResponse:
        clean_id = self._strip_prefix(source_id)
        client = self._get_client()
        music_filter = self._filter(include_music_videos=False)
        raw = await self._call_ytm(client.get_watch_playlist, videoId=clean_id, limit=limit)
        if not isinstance(raw, dict):
            return SearchResponse(query=clean_id, filter_category="radio", items=[], music_filter_applied=True)

        items: list[Track] = []
        for item in raw.get("tracks") or []:
            track = music_filter.normalize_ytm_item(item, default_result_type=ResultType.SONG)
            if track is not None:
                items.append(track)

        return music_filter.apply_to_search(
            SearchResponse(
                query=clean_id,
                filter_category="radio",
                items=items,
                music_filter_applied=True,
            )
        )

    async def get_playlist(self, playlist_id: str) -> PlaylistSummary | None:
        clean_id = self._strip_prefix(playlist_id)
        client = self._get_client()
        music_filter = self._filter(include_music_videos=False)
        raw = await self._call_ytm(client.get_playlist, clean_id, limit=100)
        if not isinstance(raw, dict) or not raw.get("title"):
            return None

        tracks: list[Track] = []
        for item in raw.get("tracks") or []:
            track = music_filter.normalize_ytm_item(item, default_result_type=ResultType.SONG)
            if track is not None:
                tracks.append(track)

        summary = PlaylistSummary(
            id=f"ytm:{clean_id}",
            source=SourceType.YOUTUBE_MUSIC,
            source_id=clean_id,
            title=str(raw["title"]).strip(),
            description=raw.get("description"),
            track_count=len(tracks),
            artwork_url=pick_best_thumbnail(raw.get("thumbnails")),
            tracks=tracks,
            music_filter_applied=True,
        )
        return music_filter.apply_to_playlist(summary)

    async def search_podcasts(self, query: str, limit: int = 20) -> PodcastSearchResponse:
        client = self._get_client()
        podcast_filter = self._podcast_filter()

        raw_shows = await self._call_ytm(client.search, query, filter="podcasts", limit=limit)
        raw_episodes = await self._call_ytm(client.search, query, filter="episodes", limit=limit)

        shows: list[PodcastShowSummary] = []
        seen_shows: set[str] = set()
        for raw_show in raw_shows or []:
            normalized = podcast_filter.normalize_ytm_item(
                raw_show,
                default_result_type=ResultType.PODCAST_SHOW,
                category="podcasts",
            )
            if (
                normalized is not None
                and normalized.result_type == ResultType.PODCAST_SHOW
                and normalized.id not in seen_shows
            ):
                seen_shows.add(normalized.id)
                host = normalized.artists[0].name if normalized.artists else None
                shows.append(
                    PodcastShowSummary(
                        id=normalized.id,
                        source=SourceType.YOUTUBE_MUSIC,
                        source_id=normalized.source_id,
                        title=normalized.title,
                        host=host,
                        description=raw_show.get("description") if isinstance(raw_show, dict) else None,
                        artwork_url=normalized.artwork_url,
                        official_watch_url=f"https://www.youtube.com/playlist?list={normalized.source_id}",
                    )
                )

        episodes: list[PodcastEpisodeItem] = []
        seen_episodes: set[str] = set()
        for raw_ep in raw_episodes or []:
            normalized = podcast_filter.normalize_ytm_item(
                raw_ep,
                default_result_type=ResultType.PODCAST_EPISODE,
                category="episodes",
            )
            if (
                normalized is not None
                and normalized.result_type == ResultType.PODCAST_EPISODE
                and normalized.id not in seen_episodes
            ):
                seen_episodes.add(normalized.id)
                raw_podcast = raw_ep.get("podcast") if isinstance(raw_ep, dict) else None
                show_id = (
                    f"ytm:{raw_podcast.get('id')}"
                    if isinstance(raw_podcast, dict) and raw_podcast.get("id")
                    else "ytm:unknown_show"
                )
                show_title = (
                    str(raw_podcast.get("name")).strip()
                    if isinstance(raw_podcast, dict) and raw_podcast.get("name")
                    else (normalized.artists[0].name if normalized.artists else "Podcast")
                )
                episodes.append(
                    PodcastEpisodeItem(
                        id=normalized.id,
                        source=SourceType.YOUTUBE_MUSIC,
                        source_id=normalized.source_id,
                        show_id=show_id,
                        show_title=show_title,
                        title=normalized.title,
                        description=raw_ep.get("description") if isinstance(raw_ep, dict) else None,
                        published_label=raw_ep.get("date") if isinstance(raw_ep, dict) else None,
                        duration_seconds=normalized.duration_seconds,
                        artwork_url=normalized.artwork_url,
                        metadata_only=True,
                        official_watch_url=f"https://www.youtube.com/watch?v={normalized.source_id}",
                    )
                )

        return PodcastSearchResponse(
            query=query,
            shows=shows,
            episodes=episodes,
            podcast_isolation_active=True,
        )

    async def get_podcast_show(self, show_id: str) -> PodcastShowDetailResponse | None:
        clean_id = self._strip_prefix(show_id)
        client = self._get_client()
        podcast_filter = self._podcast_filter()
        raw = await self._call_ytm(client.get_podcast, clean_id, limit=100)
        if not isinstance(raw, dict) or not raw.get("title"):
            return None

        show_title = str(raw["title"]).strip()
        raw_author = raw.get("author")
        host: str | None = None
        if isinstance(raw_author, dict) and raw_author.get("name"):
            host = str(raw_author["name"]).strip()
        elif isinstance(raw_author, str) and raw_author.strip():
            host = raw_author.strip()
        show_artwork = pick_best_thumbnail(raw.get("thumbnails"))

        episodes: list[PodcastEpisodeItem] = []
        for raw_ep in raw.get("episodes") or []:
            if not isinstance(raw_ep, dict):
                continue
            enriched = dict(raw_ep)
            enriched.setdefault("resultType", "episode")
            if not enriched.get("thumbnails") and raw.get("thumbnails"):
                enriched["thumbnails"] = raw.get("thumbnails")
            normalized = podcast_filter.normalize_ytm_item(
                enriched,
                default_result_type=ResultType.PODCAST_EPISODE,
                category="episodes",
            )
            if normalized is None:
                continue
            episodes.append(
                PodcastEpisodeItem(
                    id=normalized.id,
                    source=SourceType.YOUTUBE_MUSIC,
                    source_id=normalized.source_id,
                    show_id=f"ytm:{clean_id}",
                    show_title=show_title,
                    title=normalized.title,
                    description=raw_ep.get("description"),
                    published_label=raw_ep.get("date"),
                    duration_seconds=normalized.duration_seconds,
                    artwork_url=normalized.artwork_url or show_artwork,
                    metadata_only=True,
                    official_watch_url=f"https://www.youtube.com/watch?v={normalized.source_id}",
                )
            )

        return PodcastShowDetailResponse(
            id=f"ytm:{clean_id}",
            source=SourceType.YOUTUBE_MUSIC,
            source_id=clean_id,
            title=show_title,
            host=host,
            description=raw.get("description"),
            artwork_url=show_artwork,
            official_watch_url=f"https://www.youtube.com/playlist?list={clean_id}",
            episodes=episodes,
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
        clean_id = self._strip_prefix(source_id)
        client = self._get_client()
        raw = await self._call_ytm(client.get_song, clean_id)
        if not isinstance(raw, dict) or not raw.get("videoDetails"):
            raise CatalogNotFound(f"Track '{clean_id}' not found on YouTube Music.")

        playability = raw.get("playabilityStatus") or {}
        if playability.get("status") == "ERROR":
            reason = playability.get("reason") or "Track is unplayable."
            raise StreamResolutionError(str(reason))

        streaming = raw.get("streamingData") or {}
        adaptive = [
            fmt
            for fmt in (streaming.get("adaptiveFormats") or [])
            if isinstance(fmt, dict) and str(fmt.get("mimeType") or "").startswith("audio/")
        ]

        cap = _QUALITY_BITRATE_CAP_KBPS[quality]
        accepted = [c.strip().lower() for c in (accept_codecs or []) if c.strip()]
        pref_norm = preferred_codec.strip().lower() if preferred_codec else None

        sorted_fmts = sorted(
            adaptive,
            key=lambda f: int((f.get("bitrate") or 0) // 1000),
            reverse=True,
        )

        compatible_fmts = (
            [
                f
                for f in sorted_fmts
                if is_codec_accepted(normalize_codec_name(str(f.get("mimeType") or "")), accepted)
            ]
            if accepted
            else sorted_fmts
        )

        selected: dict[str, Any] | None = None
        is_transcoded = False
        transcode_source_codec: str | None = None

        if compatible_fmts:
            under_cap = [
                f for f in compatible_fmts if int((f.get("bitrate") or 0) // 1000) <= cap
            ]
            pool = under_cap if under_cap else [compatible_fmts[-1]]
            if pref_norm:
                matched_pref = [
                    f
                    for f in pool
                    if normalize_codec_name(str(f.get("mimeType") or "")) == pref_norm
                ]
                selected = matched_pref[0] if matched_pref else pool[0]
            else:
                selected = pool[0]
        elif sorted_fmts and accepted:
            native = sorted_fmts[0]
            native_codec = normalize_codec_name(str(native.get("mimeType") or ""))
            if not allow_transcode:
                raise StreamResolutionError(
                    f"No compatible audio stream for client codecs ({','.join(accepted)}); source requires transcode."
                )
            target_codec = select_transcode_target(native_codec, accepted)
            selected = native
            is_transcoded = target_codec is not None
            transcode_source_codec = native_codec
        else:
            target_codec = None

        bitrate_kbps = (
            max(1, int(selected["bitrate"]) // 1000)
            if selected and selected.get("bitrate")
            else None
        )
        raw_mime = str(selected.get("mimeType") or "") if selected else ""
        native_codec = normalize_codec_name(raw_mime)
        codec = (
            select_transcode_target(native_codec, accepted)
            if is_transcoded and accepted
            else native_codec
        )
        sample_rate_val = selected.get("audioSampleRate") if selected else None
        sample_rate_hz = (
            int(sample_rate_val)
            if sample_rate_val is not None and str(sample_rate_val).isdigit()
            else None
        )
        loudness_val = (
            selected.get("loudnessDb")
            if selected and selected.get("loudnessDb") is not None
            else ((raw.get("playerConfig") or {}).get("audioConfig") or {}).get("loudnessDb")
        )
        loudness_db = float(loudness_val) if isinstance(loudness_val, (int, float)) else None

        # YouTube Music catalog is strictly metadata-only unless an official, documented playback
        # interface explicitly authorizes playback. Do not return playable stream URLs.
        expires_in_sec = int(streaming.get("expiresInSeconds") or 21600)
        expires_at_ms = int((time.time() + expires_in_sec) * 1000)

        return StreamResolution(
            track_id=f"ytm:{clean_id}",
            source=SourceType.YOUTUBE_MUSIC,
            source_id=clean_id,
            status=PlaybackStatus.UNSUPPORTED_SOURCE,
            playback_mode=PlaybackMode.NONE,
            audio_only=True,
            stream_url=None,
            expires_at_epoch_ms=expires_at_ms,
            codec=codec,
            mime_type=raw_mime.split(";")[0].strip() or None,
            bitrate_kbps=bitrate_kbps,
            sample_rate_hz=sample_rate_hz,
            loudness_db=loudness_db,
            quality=quality,
            is_transcoded=is_transcoded,
            transcode_source_codec=transcode_source_codec,
            accepted_codecs=accepted,
            offline_permitted=False,
            requires_client_resolver=False,
            metadata_only=True,
            official_watch_url=f"https://www.youtube.com/watch?v={clean_id}",
            error_code="metadata_only_source",
            error_message=(
                "YouTube Music provides catalog metadata only; watch in the official "
                "YouTube player or YouTube app."
            ),
        )

    @staticmethod
    def _pick_video_only_format(
        adaptive_formats: list[dict[str, Any]],
        max_height: int,
    ) -> dict[str, Any] | None:
        video_only: list[dict[str, Any]] = []
        for fmt in adaptive_formats:
            if not isinstance(fmt, dict):
                continue
            mime = str(fmt.get("mimeType") or "").lower()
            if not mime.startswith("video/"):
                continue
            if not fmt.get("url"):
                continue
            height = fmt.get("height")
            if isinstance(height, int) and height > max_height:
                continue
            video_only.append(fmt)

        if not video_only:
            return None

        return max(
            video_only,
            key=lambda f: (
                int(f.get("height") or 0),
                1 if "mp4" in str(f.get("mimeType") or "").lower() else 0,
                int(f.get("bitrate") or 0),
            ),
        )

    async def resolve_clip(
        self,
        source_id: str,
        max_height: int = 480,
    ) -> ClipResolution:
        clean_id = self._strip_prefix(source_id)
        bounded_height = min(480, max(144, max_height))
        client = self._get_client()
        raw = await self._call_ytm(client.get_song, clean_id)
        if not isinstance(raw, dict) or not raw.get("videoDetails"):
            raise CatalogNotFound(f"Track '{clean_id}' not found on YouTube Music.")

        details = raw.get("videoDetails") or {}
        streaming = raw.get("streamingData") or {}
        selected = self._pick_video_only_format(
            streaming.get("adaptiveFormats") or [],
            max_height=bounded_height,
        )

        length_val = details.get("lengthSeconds")
        duration_ms = (int(length_val) * 1000) if str(length_val or "").isdigit() else 12000
        loop_end_ms = max(2000, min(8000, duration_ms))
        expires_in_sec = int(streaming.get("expiresInSeconds") or 21600)
        expires_at_ms = int((time.time() + expires_in_sec) * 1000)

        return ClipResolution(
            track_id=f"ytm:{clean_id}",
            source=SourceType.YOUTUBE_MUSIC,
            source_id=clean_id,
            video_only=True,
            clip_url=None,
            max_height=bounded_height,
            width=int(selected["width"]) if selected and isinstance(selected.get("width"), int) else None,
            height=int(selected["height"]) if selected and isinstance(selected.get("height"), int) else None,
            mime_type=str(selected["mimeType"]) if selected and selected.get("mimeType") else None,
            loop_start_ms=0,
            loop_end_ms=loop_end_ms,
            expires_at_epoch_ms=expires_at_ms,
        )
