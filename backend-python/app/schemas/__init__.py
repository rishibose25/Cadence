try:
    from .track import (
        CONTRACT_VERSION,
        AlbumRef,
        ApiError,
        ArtistRef,
        DataApiHealthStatus,
        DataApiQuotaEstimate,
        HealthResponse,
        PlaylistSummary,
        ResultType,
        SearchResponse,
        SourceType,
        StreamQuality,
        StreamResolution,
        Track,
    )
except ImportError:
    CONTRACT_VERSION = "1.0.0"

__all__ = [
    "CONTRACT_VERSION",
    "AlbumRef",
    "ApiError",
    "ArtistRef",
    "DataApiHealthStatus",
    "DataApiQuotaEstimate",
    "HealthResponse",
    "PlaylistSummary",
    "ResultType",
    "SearchResponse",
    "SourceType",
    "StreamQuality",
    "StreamResolution",
    "Track",
]
