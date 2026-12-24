from fastapi import APIRouter, Depends, Request

from app.config import Settings, get_settings
from app.dependencies import get_data_api_client
from app.schemas.track import DataApiHealthStatus, DataApiQuotaEstimate, HealthResponse
from app.schemas.ytdlp import YtdlpHealthBlock
from app.services.innertube import InnerTubeService
from app.services.youtube_data_api_client import YouTubeDataApiClient
from app.services.ytdlp import YtdlpWorkerPool
from app.services.ytdlp.cache import YtdlpSearchCache, YtdlpResolveCache

router = APIRouter(tags=["health"])


def get_ytdlp_pool(request: Request) -> YtdlpWorkerPool | None:
    return getattr(request.app.state, "ytdlp_worker_pool", None)


def get_search_cache(request: Request) -> YtdlpSearchCache | None:
    return getattr(request.app.state, "ytdlp_search_cache", None)


def get_resolve_cache(request: Request) -> YtdlpResolveCache | None:
    return getattr(request.app.state, "ytdlp_resolve_cache", None)


@router.get("/health", response_model=HealthResponse, summary="Backend health check")
async def health_check(
    request: Request,
    settings: Settings = Depends(get_settings),
    data_api_client: YouTubeDataApiClient = Depends(get_data_api_client),
    ytdlp_pool: YtdlpWorkerPool | None = Depends(get_ytdlp_pool),
    search_cache: YtdlpSearchCache | None = Depends(get_search_cache),
    resolve_cache: YtdlpResolveCache | None = Depends(get_resolve_cache),
) -> HealthResponse:
    snap = await data_api_client.diagnostics_snapshot()
    data_api_status = DataApiHealthStatus(
        enabled=snap.enabled,
        configured=snap.configured,
        provider_status=snap.provider_status,  # type: ignore[arg-type]
        circuit_state=snap.circuit_state.value,  # type: ignore[arg-type]
        search_primary=snap.search_primary,  # type: ignore[arg-type]
        quota_estimate=DataApiQuotaEstimate(
            window_date_pt=snap.window_date_pt,
            resets_at_utc=snap.resets_at_utc,
            general_used=snap.general_used,
            general_limit=snap.general_limit,
            podcast_job_reserved=snap.podcast_job_reserved,
            search_used=snap.search_used,
            search_limit=snap.search_limit,
            search_user_reserved=snap.search_user_reserved,
        ),
        last_error=snap.last_error,
        last_error_code=snap.last_error_code,
        last_error_at=snap.last_error_at,
        metadata_oldest_age_seconds=snap.metadata_oldest_age_seconds,
        metadata_newest_age_seconds=snap.metadata_newest_age_seconds,
        cached_entries_count=snap.cached_entries_count,
    )

    # Build ytdlp health block
    ytdlp_block = None
    if settings.ytdlp_enabled:
        pool_stats = ytdlp_pool.get_stats() if ytdlp_pool else None
        search_cache_size = len(search_cache._memory_cache) if search_cache else 0
        resolve_cache_size = len(resolve_cache._memory_cache) if resolve_cache else 0

        ytdlp_block = YtdlpHealthBlock(
            version=settings.ytdlp_version_expected,
            enabled=settings.ytdlp_enabled,
            # E11: workers_busy is live in-flight extractions (was pool size,
            # which misleadingly reported e.g. 2 at idle).
            workers_busy=pool_stats.in_flight if pool_stats else 0,
            workers_total=pool_stats.active_workers if pool_stats else 0,
            total_calls=pool_stats.total_calls if pool_stats else 0,
            timeouts=pool_stats.timeouts if pool_stats else 0,
            errors=pool_stats.errors if pool_stats else 0,
            singleflight_hits=pool_stats.singleflight_hits if pool_stats else 0,
            pool_recycles=pool_stats.pool_recycles if pool_stats else 0,
            cache={
                "search_entries": search_cache_size,
                "resolve_entries": resolve_cache_size,
            },
        )

    innertube_service: InnerTubeService | None = getattr(request.app.state, "innertube_service", None)
    innertube_block = innertube_service.health_block() if innertube_service is not None else None

    return HealthResponse(
        status="ok",
        service=settings.service_name,
        version=settings.service_version,
        contract_version=settings.contract_version,
        music_filter_active=True,
        database_configured=bool(settings.database_url),
        redis_configured=bool(settings.redis_url),
        data_api=data_api_status,
        ytdlp=ytdlp_block,
        innertube=innertube_block,
    )
