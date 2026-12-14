"""Input validation and canonical URL building for yt-dlp operations (E2).

All client input is data (IDs, queries); server builds canonical YouTube URLs.
No raw client URLs are ever passed to yt-dlp.
"""

from __future__ import annotations

import re
import urllib.parse
from dataclasses import dataclass
from enum import Enum
from typing import Literal


# --- Strict ID patterns ---
# YouTube video ID: 11 chars, base64url alphabet (alphanumeric + -_)
VIDEO_ID_RE = re.compile(r"^[A-Za-z0-9_-]{11}$")
# YouTube playlist ID: typically PL... or UU... or OLAK... (various prefixes)
PLAYLIST_ID_RE = re.compile(r"^(PL|UU|OLAK|RD|FL|LL|WL)[A-Za-z0-9_-]{10,}$")


class SearchKind(str, Enum):
    ALL = "all"
    MUSIC = "music"
    PODCAST = "podcast"


class SearchSort(str, Enum):
    RELEVANCE = "relevance"
    RECENT = "recent"  # UNVERIFIED (U11) — may return 501 until verified


@dataclass(frozen=True)
class ValidatedVideoId:
    video_id: str

    @classmethod
    def parse(cls, raw: str) -> ValidatedVideoId:
        cleaned = raw.strip()
        if not VIDEO_ID_RE.fullmatch(cleaned):
            raise ValueError("Invalid video_id format (must be 11-char YouTube ID).")
        return cls(video_id=cleaned)

    def canonical_url(self) -> str:
        return f"https://www.youtube.com/watch?v={self.video_id}"


@dataclass(frozen=True)
class ValidatedPlaylistId:
    playlist_id: str

    @classmethod
    def parse(cls, raw: str) -> ValidatedPlaylistId:
        cleaned = raw.strip()
        if not PLAYLIST_ID_RE.fullmatch(cleaned):
            raise ValueError("Invalid playlist_id format.")
        return cls(playlist_id=cleaned)

    def canonical_url(self) -> str:
        return f"https://www.youtube.com/playlist?list={self.playlist_id}"


@dataclass(frozen=True)
class ValidatedSearchQuery:
    query: str
    kind: SearchKind
    limit: int
    sort: SearchSort

    MAX_QUERY_LEN = 200
    MAX_LIMIT = 50
    DEFAULT_LIMIT = 20

    @classmethod
    def parse(
        cls,
        raw_query: str,
        kind: str | SearchKind = SearchKind.ALL,
        limit: int = DEFAULT_LIMIT,
        sort: str | SearchSort = SearchSort.RELEVANCE,
    ) -> ValidatedSearchQuery:
        # Strip control chars, null bytes, excessive whitespace
        if not isinstance(raw_query, str):
            raise ValueError("Query must be a string.")
        # Remove control characters (ASCII 0-31, 127) and null bytes
        cleaned = "".join(
            ch for ch in raw_query if ch == "\t" or ch == "\n" or (ord(ch) >= 32 and ord(ch) != 127)
        )
        cleaned = " ".join(cleaned.split())  # collapse whitespace
        cleaned = cleaned.strip()
        if not cleaned:
            raise ValueError("Query must not be empty after sanitization.")
        if len(cleaned) > cls.MAX_QUERY_LEN:
            raise ValueError(f"Query too long (max {cls.MAX_QUERY_LEN} chars).")

        # Kind
        if isinstance(kind, str):
            try:
                kind_enum = SearchKind(kind.lower())
            except ValueError:
                raise ValueError(f"Invalid kind: {kind}. Must be one of: all, music, podcast.")
        else:
            kind_enum = kind

        # Limit
        if not isinstance(limit, int) or limit < 1 or limit > cls.MAX_LIMIT:
            raise ValueError(f"Limit must be an integer between 1 and {cls.MAX_LIMIT}.")

        # Sort
        if isinstance(sort, str):
            try:
                sort_enum = SearchSort(sort.lower())
            except ValueError:
                raise ValueError(f"Invalid sort: {sort}. Must be 'relevance' or 'recent'.")
        else:
            sort_enum = sort

        return cls(query=cleaned, kind=kind_enum, limit=limit, sort=sort_enum)

    def ytsearch_prefix(self) -> str:
        """Builds the yt-dlp search prefix (V8: ytsearchN:query)."""
        return f"ytsearch{self.limit}:{self.query}"


@dataclass(frozen=True)
class ValidatedResolveParams:
    video_id: str
    kind: Literal["music", "podcast"]
    quality: Literal["low", "normal", "high", "best"]
    accept_codecs: list[str] | None

    @classmethod
    def parse(
        cls,
        video_id: str,
        kind: str = "music",
        quality: str = "high",
        accept_codecs: str | None = None,
    ) -> ValidatedResolveParams:
        vid = ValidatedVideoId.parse(video_id).video_id
        if kind not in ("music", "podcast"):
            raise ValueError("kind must be 'music' or 'podcast'.")
        if quality not in ("low", "normal", "high", "best"):
            raise ValueError("quality must be one of: low, normal, high, best.")
        codecs = None
        if accept_codecs:
            codecs = [c.strip().lower() for c in accept_codecs.split(",") if c.strip()]
        return cls(
            video_id=vid,
            kind=kind,  # type: ignore[arg-type]
            quality=quality,  # type: ignore[arg-type]
            accept_codecs=codecs,
        )

    def canonical_url(self) -> str:
        return f"https://www.youtube.com/watch?v={self.video_id}"


def build_music_search_url(query: str) -> str:
    """Builds music.youtube.com search URL (V9 YoutubeMusicSearchURLIE)."""
    encoded = urllib.parse.quote_plus(query)
    return f"https://music.youtube.com/search?q={encoded}"


def validate_no_raw_url(raw: str, field_name: str) -> None:
    """Rejects any input that looks like a raw YouTube URL (defense in depth)."""
    if not isinstance(raw, str):
        return
    lowered = raw.lower()
    if any(host in lowered for host in ("youtube.com", "youtu.be", "music.youtube.com")):
        raise ValueError(f"{field_name} must be an ID or query, not a raw URL.")