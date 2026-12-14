"""Router for yt-dlp backed search: GET /v1/search (E2)."""

from fastapi import APIRouter, Depends, Header, HTTPException, Query, Request

from app.config import Settings, get_settings
from app.dependencies import get_storage
from app.db.session import BackendStorage
from app.schemas.ytdlp import SearchResponse, ErrorEnvelope
from app.services.ytdlp import YtdlpSearchService, YtdlpWorkerPool
from app.services.ytdlp.validation import SearchKind, SearchSort
from app.services.playback_trace import emit_server_trace

router = APIRouter(prefix="/v1", tags=["yt-dlp search"])


def get_worker_pool(request: Request) -> YtdlpWorkerPool:
    pool: YtdlpWorkerPool | None = getattr(request.app.state, "ytdlp_worker_pool", None)
    if pool is None:
        raise HTTPException(status_code=503, detail="yt-dlp worker pool not initialized")
    return pool


def get_search_service(
    worker_pool: YtdlpWorkerPool = Depends(get_worker_pool),
    settings: Settings = Depends(get_settings),
) -> YtdlpSearchService:
    return YtdlpSearchService(settings=settings, worker_pool=worker_pool)


@router.get(
    "/search",
    response_model=SearchResponse,
    summary="Search tracks, playlists/shows and episodes (yt-dlp backed)",
    responses={
        400: {"model": ErrorEnvelope, "description": "Invalid query/limit/sort"},
        429: {"model": ErrorEnvelope, "description": "Rate limited"},
        503: {"model": ErrorEnvelope, "description": "Service unavailable"},
        504: {"model": ErrorEnvelope, "description": "Timeout"},
    },
)
async def search(
    q: str = Query(..., min_length=1, max_length=200, description="Search query (never a URL)"),
    kind: SearchKind = Query(SearchKind.ALL, description="Result kind filter"),
    limit: int = Query(20, ge=1, le=50, description="Max results"),
    sort: SearchSort = Query(SearchSort.RELEVANCE, description="Sort order (recent UNVERIFIED)"),
    x_request_id: str = Header(default="unknown", alias="X-Request-Id"),
    service: YtdlpSearchService = Depends(get_search_service),
    storage: BackendStorage | None = Depends(get_storage),
) -> SearchResponse:
    """Searches YouTube via yt-dlp and returns structured results.

    - `q`: sanitized server-side (trim, strip control chars, length cap)
    - `kind`: all | music | podcast (heuristic inference)
    - `limit`: capped at 50
    - `sort`: relevance | recent (recent returns 501 until ytsearchdate verified)
    - Results cached short-TTL (E3)
    """
    if sort == SearchSort.RECENT:
        # UNVERIFIED (U11): ytsearchdate not found at checked master
        raise HTTPException(
            status_code=501,
            detail={
                "code": "InvalidInput",
                "message": "Sort 'recent' not yet supported (ytsearchdate unavailable).",
                "recovery_action": "use_relevance",
                "retryable": False,
                "request_id": x_request_id,
            },
        )

    return await service.search(
        query=q,
        kind=kind.value,
        limit=limit,
        sort=sort.value,
        request_id=x_request_id,
    )