"""yt-dlp service package (E2/E3).

Exports public service classes and typed errors.
"""

try:
    from .errors import (
        YtdlpErrorCode,
        TypedYtdlpError,
        map_ytdlp_exception,
        raise_typed_error,
    )
    from .validation import (
        ValidatedVideoId,
        ValidatedPlaylistId,
        ValidatedSearchQuery,
        ValidatedResolveParams,
        SearchKind,
        SearchSort,
        VIDEO_ID_RE,
        PLAYLIST_ID_RE,
        build_music_search_url,
        validate_no_raw_url,
    )
    from .formats import AudioFormat, filter_audio_only, rank_formats, select_best_format
    from .mapping import map_resolved_stream, map_search_results, map_episodes
    from .client import build_ytdlp_options, extract_info, resolve_video, search_ytsearch
    from .worker import YtdlpWorkerPool, WorkerStats
    from .search import YtdlpSearchService
    from .resolve import YtdlpResolveService
    from .cache import YtdlpSearchCache, YtdlpResolveCache
    from .ytdlp_proxy import YtdlpRangeProxy, UpstreamProxyError, InvalidRangeError
except ImportError:
    # Allow partial imports during development
    pass

__all__ = [
    # Errors
    "YtdlpErrorCode",
    "TypedYtdlpError",
    "map_ytdlp_exception",
    "raise_typed_error",
    # Validation
    "ValidatedVideoId",
    "ValidatedPlaylistId",
    "ValidatedSearchQuery",
    "ValidatedResolveParams",
    "SearchKind",
    "SearchSort",
    "VIDEO_ID_RE",
    "PLAYLIST_ID_RE",
    "build_music_search_url",
    "validate_no_raw_url",
    # Formats
    "AudioFormat",
    "filter_audio_only",
    "rank_formats",
    "select_best_format",
    # Mapping
    "map_resolved_stream",
    "map_search_results",
    "map_episodes",
    # Client
    "build_ytdlp_options",
    "extract_info",
    "resolve_video",
    "search_ytsearch",
    # Worker
    "YtdlpWorkerPool",
    "WorkerStats",
    # Services
    "YtdlpSearchService",
    "YtdlpResolveService",
    # Cache (E3)
    "YtdlpSearchCache",
    "YtdlpResolveCache",
    # Proxy (E3)
    "YtdlpRangeProxy",
    "UpstreamProxyError",
    "InvalidRangeError",
]