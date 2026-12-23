from dataclasses import dataclass
from typing import Any

from app.schemas.track import (
    AlbumRef,
    ArtistRef,
    PlaylistSummary,
    ResultType,
    SearchResponse,
    SourceType,
    Track,
)

# Video types reported by Innertube / ytmusicapi
AUDIO_TRACK_VIDEO_TYPES = frozenset(
    {
        "MUSIC_VIDEO_TYPE_ATV",
        "MUSIC_VIDEO_TYPE_OFFICIAL_SOURCE_MUSIC",
    }
)
MUSIC_VIDEO_TYPES = frozenset(
    {
        "MUSIC_VIDEO_TYPE_OMV",
        "MUSIC_VIDEO_TYPE_UGC",
    }
)
PODCAST_VIDEO_TYPES = frozenset({"MUSIC_VIDEO_TYPE_PODCAST_EPISODE"})


def parse_duration_seconds(raw_item: dict[str, Any]) -> tuple[int | None, bool]:
    """Extract duration in seconds and detect live indicators from ytmusicapi metadata."""
    is_live = bool(raw_item.get("isLive"))
    if isinstance(raw_item.get("duration_seconds"), int):
        seconds = max(0, int(raw_item["duration_seconds"]))
        if seconds == 0 and str(raw_item.get("duration", "")).strip().upper() == "LIVE":
            is_live = True
        return seconds, is_live

    length_ms = raw_item.get("lengthSeconds") or raw_item.get("durationSeconds")
    if length_ms is not None:
        try:
            return max(0, int(length_ms)), is_live
        except (TypeError, ValueError):
            pass

    duration_text = str(raw_item.get("duration") or "").strip()
    if not duration_text:
        return None, is_live
    if duration_text.upper() == "LIVE":
        return None, True

    parts = duration_text.split(":")
    if all(part.isdigit() for part in parts) and 1 <= len(parts) <= 3:
        total = 0
        for part in parts:
            total = total * 60 + int(part)
        return total, is_live
    return None, is_live


def pick_best_thumbnail(thumbnails: Any) -> str | None:
    if not isinstance(thumbnails, list) or not thumbnails:
        return None
    best = max(
        (item for item in thumbnails if isinstance(item, dict) and item.get("url")),
        key=lambda item: (item.get("width") or 0) * (item.get("height") or 0),
        default=None,
    )
    return str(best["url"]) if best else None


def map_ytm_result_type(
    raw_item: dict[str, Any],
    fallback: ResultType = ResultType.SONG,
) -> ResultType:
    raw_type = str(raw_item.get("resultType") or "").strip().lower()
    video_type = str(raw_item.get("videoType") or "").strip().upper()

    if raw_type in ("podcast", "podcast_show"):
        return ResultType.PODCAST_SHOW
    if raw_type in ("episode", "podcast_episode") or video_type in PODCAST_VIDEO_TYPES:
        return ResultType.PODCAST_EPISODE
    if raw_type == "album":
        return ResultType.ALBUM
    if raw_type == "artist":
        return ResultType.ARTIST
    if raw_type == "playlist":
        return ResultType.PLAYLIST
    if raw_type == "video" or video_type in MUSIC_VIDEO_TYPES:
        return ResultType.VIDEO
    if raw_type == "song" or video_type in AUDIO_TRACK_VIDEO_TYPES:
        return ResultType.SONG
    return fallback


@dataclass(frozen=True)
class MusicFilterPolicy:
    """Single music-only policy owned by the Python backend.

    Default behavior excludes videos, live streams, podcasts/episodes, and tracks
    exceeding 12 minutes (720s). Enabling `include_music_videos` permits music
    videos labeled as `"Video"` while keeping playback audio-only.
    Enabling `allow_podcasts` is reserved solely for dedicated podcast routes;
    setting `only_podcasts=True` restricts output exclusively to podcast items.
    """

    include_music_videos: bool = False
    allow_podcasts: bool = False
    only_podcasts: bool = False
    max_duration_seconds: int = 720
    relaxed_video_max_duration_seconds: int = 1800
    podcast_max_duration_seconds: int = 36000


class MusicFilter:
    """Enforces audio-only music filtering across all catalog lists."""

    def __init__(self, policy: MusicFilterPolicy | None = None) -> None:
        self.policy = policy or MusicFilterPolicy()

    def is_allowed(
        self,
        track: Track,
        *,
        is_live: bool = False,
        category: str | None = None,
    ) -> bool:
        if is_live:
            return False

        is_podcast_item = track.result_type in (
            ResultType.PODCAST_SHOW,
            ResultType.PODCAST_EPISODE,
        )
        if is_podcast_item:
            if not self.policy.allow_podcasts:
                return False
            if (
                track.result_type == ResultType.PODCAST_EPISODE
                and track.duration_seconds is not None
                and track.duration_seconds > self.policy.podcast_max_duration_seconds
            ):
                return False
            return True

        if self.policy.only_podcasts:
            return False

        if track.result_type == ResultType.VIDEO:
            if not self.policy.include_music_videos:
                return False
            if (
                track.duration_seconds is not None
                and track.duration_seconds > self.policy.relaxed_video_max_duration_seconds
            ):
                return False
            return True

        # Non-track browse containers (artists/albums/playlists) don't carry track durations.
        if track.result_type in (ResultType.ALBUM, ResultType.ARTIST, ResultType.PLAYLIST):
            return True

        if category in ("uploads",) or track.badge_label == "Upload":
            return False

        if (
            not self.policy.include_music_videos
            and track.duration_seconds is not None
            and track.duration_seconds > self.policy.max_duration_seconds
        ):
            return False

        return True

    def normalize_ytm_item(
        self,
        raw_item: dict[str, Any],
        *,
        default_result_type: ResultType = ResultType.SONG,
        category: str | None = None,
    ) -> Track | None:
        if not isinstance(raw_item, dict):
            return None

        raw_category = str(raw_item.get("category") or "").strip().lower()
        if raw_category in ("uploads", "upload"):
            return None
        if raw_category in ("episodes", "podcasts", "podcast") and not self.policy.allow_podcasts:
            return None

        result_type = map_ytm_result_type(raw_item, fallback=default_result_type)
        source_id = (
            raw_item.get("videoId")
            or raw_item.get("browseId")
            or raw_item.get("playlistId")
            or raw_item.get("id")
        )
        title = (raw_item.get("title") or raw_item.get("artist") or raw_item.get("name") or "").strip()
        if not source_id or not title:
            return None

        duration_seconds, is_live = parse_duration_seconds(raw_item)

        raw_artists = raw_item.get("artists")
        artists: list[ArtistRef] = []
        if isinstance(raw_artists, list):
            for artist in raw_artists:
                if isinstance(artist, dict) and artist.get("name"):
                    artists.append(ArtistRef(id=artist.get("id"), name=str(artist["name"]).strip()))
                elif isinstance(artist, str) and artist.strip():
                    artists.append(ArtistRef(name=artist.strip()))
        elif isinstance(raw_item.get("author"), str) and raw_item["author"].strip():
            artists.append(ArtistRef(name=raw_item["author"].strip()))

        raw_album = raw_item.get("album")
        album: AlbumRef | None = None
        if isinstance(raw_album, dict) and raw_album.get("name"):
            album = AlbumRef(
                id=raw_album.get("id"),
                title=str(raw_album["name"]).strip(),
                year=raw_item.get("year") if isinstance(raw_item.get("year"), int) else None,
            )
        elif isinstance(raw_album, str) and raw_album.strip():
            album = AlbumRef(title=raw_album.strip())

        artwork_url = pick_best_thumbnail(raw_item.get("thumbnails"))
        badge_label = "Video · YouTube" if result_type == ResultType.VIDEO else "Metadata only · YouTube"
        watch_url = (
            f"https://www.youtube.com/playlist?list={source_id}"
            if result_type in (ResultType.PLAYLIST, ResultType.PODCAST_SHOW)
            else f"https://www.youtube.com/watch?v={source_id}"
        )

        track = Track(
            id=f"ytm:{source_id}",
            source=SourceType.YOUTUBE_MUSIC,
            source_id=str(source_id),
            result_type=result_type,
            title=title,
            artists=artists,
            album=album,
            duration_seconds=duration_seconds,
            artwork_url=artwork_url,
            is_explicit=bool(raw_item.get("isExplicit", False)),
            is_audio_only=True,
            metadata_only=True,
            badge_label=badge_label,
            official_watch_url=watch_url,
        )
        if not self.is_allowed(track, is_live=is_live, category=category):
            return None
        return track

    def filter_tracks(self, tracks: list[Track]) -> list[Track]:
        return [track for track in tracks if self.is_allowed(track)]

    def apply_to_search(self, response: SearchResponse) -> SearchResponse:
        return response.model_copy(
            update={
                "items": self.filter_tracks(response.items),
                "music_filter_applied": True,
            }
        )

    def apply_to_playlist(self, playlist: PlaylistSummary) -> PlaylistSummary:
        filtered = self.filter_tracks(playlist.tracks)
        return playlist.model_copy(
            update={
                "tracks": filtered,
                "track_count": len(filtered),
                "music_filter_applied": True,
            }
        )
