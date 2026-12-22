"""Router for yt-dlp podcast episodes: GET /v1/podcasts/{id}/episodes (E4)."""

from fastapi import APIRouter, Depends, Header, HTTPException, Query, Request

from app.config import Settings, get_settings
from app.schemas.ytdlp import EpisodeListResponse, ErrorEnvelope
from app.services.ytdlp import YtdlpWorkerPool
from app.services.ytdlp.validation import ValidatedPlaylistId
from app.services.ytdlp.mapping import map_episodes
from app.services.ytdlp.errors import map_ytdlp_exception, raise_typed_error, TypedYtdlpError, YtdlpErrorCode
from app.services.playback_trace import emit_server_trace
from app.services.ytdlp.rate_limit import require_ytdlp_access

router = APIRouter(prefix="/v1", tags=["yt-dlp podcasts"], dependencies=[Depends(require_ytdlp_access)])


def get_worker_pool(request: Request) -> YtdlpWorkerPool:
    pool: YtdlpWorkerPool | None = getattr(request.app.state, "ytdlp_worker_pool", None)
    if pool is None:
        raise HTTPException(status_code=503, detail="yt-dlp worker pool not initialized")
    return pool


@router.get(
    "/podcasts/{id}/episodes",
    response_model=EpisodeListResponse,
    summary="List episodes of a podcast show / playlist (flat extraction)",
    responses={
        400: {"model": ErrorEnvelope, "description": "Invalid playlist_id"},
        403: {"model": ErrorEnvelope, "description": "Private/geo-blocked"},
        404: {"model": ErrorEnvelope, "description": "Not found"},
        503: {"model": ErrorEnvelope, "description": "Extractor outdated"},
        504: {"model": ErrorEnvelope, "description": "Timeout"},
    },
)
async def get_podcast_episodes(
    id: str,
    limit: int = Query(50, ge=1, le=100),
    x_request_id: str = Header(default="unknown", alias="X-Request-Id"),
    worker_pool: YtdlpWorkerPool = Depends(get_worker_pool),
    settings: Settings = Depends(get_settings),
) -> EpisodeListResponse:
    """Lists podcast episodes via flat playlist extraction.

    - `id`: validated playlist_id only (never a raw URL)
    - `limit`: max episodes to return
    - Uses extract_flat=True for efficiency
    """
    # Validate playlist_id
    try:
        playlist = ValidatedPlaylistId.parse(id)
    except ValueError as exc:
        raise_typed_error(
            TypedYtdlpError(
                code=YtdlpErrorCode.INVALID_INPUT,
                http_status=400,
                message=str(exc),
                recovery_action="fix_input",
                retryable=False,
            ),
            x_request_id,
        )

    # Execute in worker pool
    try:
        raw_info = await worker_pool.run_episodes(playlist.playlist_id)
    except TimeoutError as exc:
        raise_typed_error(map_ytdlp_exception(exc, operation="episodes"), x_request_id)
    except Exception as exc:
        raise_typed_error(map_ytdlp_exception(exc, operation="episodes"), x_request_id)

    # Map results
    try:
        playlist_title, episodes = map_episodes(raw_info, playlist.playlist_id)
        # Apply limit
        episodes = episodes[:limit]
    except Exception as exc:
        raise_typed_error(
            TypedYtdlpError(
                code=YtdlpErrorCode.UNKNOWN,
                http_status=500,
                message="Failed to process episode list.",
                recovery_action="generic_retry",
                retryable=False,
            ),
            x_request_id,
        )

    return EpisodeListResponse(
        playlist_id=playlist.playlist_id,
        title=playlist_title,
        episodes=episodes,
        cached=False,  # E3 adds caching
    )